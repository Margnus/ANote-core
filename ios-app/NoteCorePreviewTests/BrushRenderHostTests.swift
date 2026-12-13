import XCTest
import CoreGraphics
import CoreText
import CryptoKit
import Darwin
import ImageIO
import UIKit
import NoteCanvasPrototype
@testable import NoteCorePreview

// Actual app-host Kotlin/Native render -> existing Swift worker -> CGImage responsibility.
final class BrushRenderHostTests: XCTestCase {
    @MainActor func testOriginalProviderInputHistoryAndSaveFlightRetainIndependentResponsibilities() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-owner-overlap-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let lock = NSLock(), entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        var armWrite = false
        defer { release.signal() } // Cleanup only; successful assertions below require explicit real IO completion.
        let budget = try DocumentBudget(maxPages: 128, maxObjects: 2, liveBytes: 8*1024*1024,
            journalEntries: 4096, journalBytes: 32*1024*1024, identityBytes: 4*1024*1024,
            historyEntries: 128, historyBytes: 8*1024*1024, inputBytes: 2*1024*1024)
        let model = PreviewModel(directory: directory, documentBudget: budget, observeWriteBoundary: { boundary in
            guard boundary == .beforeAtomicWrite else { return }
            let pause = lock.withLock { let value = armWrite; armWrite = false; return value }
            if pause { entered.signal(); release.wait() }
        })
        model.create(); let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.setPaper(width: 200, height: 200, paper: .blank))
        for x in [40.0, 80.0] {
            XCTAssertTrue(note.beginStroke(x: x, y: 40, pressure: 0.25, timeMicros: 1))
            XCTAssertTrue(note.endStroke(x: x+5, y: 45, pressure: 0.75, timeMicros: 2))
        }
        model.changed()
        let file = directory.appendingPathComponent(note.documentId + ".ncp")
        try await eventually { model.ownerRetirementStatus.pendingWrites == 0 && model.status.hasPrefix("已保存") }
        let view = InkUIView(note: note); view.renderModel = model; view.contentScaleFactor = 1
        view.frame = CGRect(x: 0, y: 0, width: 200, height: 200); view.layoutIfNeeded()
        _ = viewImage(view); try await eventually { model.inkFramePublications > 0 }
        var provider: CGDataProvider?
        try model.retainInkSourceForTesting { provider = $0 }
        XCTAssertNotNil(provider); let nativeBytes = model.inkChargedBytes; XCTAssertGreaterThan(nativeBytes, 0)
        // Inspect the original ledger only; never create a test replacement authority or ledger.
        let ledger = try XCTUnwrap(Mirror(reflecting: model).children.first { $0.label == "ledger" }?.value as? PreviewSaveLedger)
        XCTAssertTrue(note.rename(value: "Old write still owns this root"))
        let old = note.captureRecovery(), oldBytes = try old.encode()
        lock.withLock { armWrite = true }
        XCTAssertTrue(model.save())
        try await eventually { entered.wait(timeout: .now()) == .success }
        XCTAssertTrue(ledger.states().count == 1 && ledger.states()[0].inFlight)
        XCTAssertEqual(ledger.chargedBytes, old.retainedByteCharge)
        let full = note.snapshot()
        XCTAssertFalse(note.beginStroke(x: 100, y: 100, pressure: 0.5, timeMicros: 3))
        XCTAssertTrue(note.snapshot() === full); XCTAssertFalse(note.hasActiveStroke); XCTAssertFalse(note.hasPendingStroke)
        XCTAssertTrue(note.undo()); XCTAssertTrue(note.undo()) // Undo rename and the second stroke; history remains charged.
        XCTAssertEqual(note.totalStrokeCount, 1)
        XCTAssertGreaterThan(note.authorityStatus().historyByteCharge, 0)
        let middle = note.captureRecovery(); XCTAssertTrue(model.save())
        XCTAssertEqual(ledger.chargedBytes, old.retainedByteCharge + middle.retainedByteCharge)
        XCTAssertTrue(note.beginStroke(x: 120, y: 140, pressure: 0.125, timeMicros: 7))
        let input = note.activeInputOperationId, inputBytes = note.inputReservedByteCharge
        XCTAssertGreaterThan(inputBytes, 0); XCTAssertNotNil(input)
        let activeRoot = note.snapshot(), historyBytes = note.authorityStatus().historyByteCharge
        let invalid = note.edit(request: PreviewEditSetPaper(width: .nan, height: 200, paper: .blank))
        XCTAssertFalse(invalid.accepted); XCTAssertEqual(invalid.failure?.kind, .invalidArgument)
        XCTAssertTrue(note.snapshot() === activeRoot)
        XCTAssertEqual(model.beginOwnerRetirement(), .inputPending)
        XCTAssertEqual(note.activeInputOperationId, input); XCTAssertEqual(note.inputReservedByteCharge, inputBytes)
        XCTAssertEqual(ledger.chargedBytes, old.retainedByteCharge + middle.retainedByteCharge)
        XCTAssertEqual(model.inkChargedBytes, nativeBytes); XCTAssertNotNil(provider)
        XCTAssertTrue(note.endStroke(x: 150, y: 160, pressure: 0.875, timeMicros: 9))
        XCTAssertEqual(note.inputReservedByteCharge, 0); XCTAssertEqual(note.totalStrokeCount, 2)
        let latest = note.captureRecovery(), latestBytes = try latest.encode()
        XCTAssertNotEqual(oldBytes, latestBytes); XCTAssertTrue(model.save())
        XCTAssertEqual(ledger.chargedBytes, old.retainedByteCharge + latest.retainedByteCharge)
        var finished = false
        XCTAssertEqual(model.beginOwnerRetirement { state in
            XCTAssertEqual(state.renderBytes, 0); XCTAssertEqual(state.pendingWrites, 0); XCTAssertTrue(state.workerStopped)
            finished = true
        }, .started)
        XCTAssertNil(model.current); XCTAssertEqual(note.authorityStatus().historyByteCharge, 0)
        XCTAssertGreaterThan(ledger.chargedBytes, 0); XCTAssertFalse(finished)
        NativeInkCanvas.dismantleUIView(view, coordinator: ())
        XCTAssertGreaterThan(model.inkChargedBytes, 0)
        release.signal() // Let the original worker really write old, ACK it, then write latest.
        try await eventually { model.ownerRetirementStatus.pendingWrites == 0 }
        XCTAssertEqual(ledger.chargedBytes, 0)
        XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), latestBytes)
        XCTAssertEqual(model.ownerRetirementStatus.phase, .retiring); XCTAssertFalse(finished)
        XCTAssertFalse(model.ownerRetirementStatus.workerStopped); XCTAssertGreaterThan(model.inkChargedBytes, 0)
        provider = nil // The real provider callback, not elapsed time, permits native settlement.
        try await eventually { finished }
        XCTAssertEqual(model.inkChargedBytes, 0); XCTAssertTrue(model.ownerRetirementStatus.workerStopped)
        let reopened = try PreviewRecoveryCodec.shared.decode(text: String(contentsOf: file, encoding: .utf8))
        XCTAssertTrue(reopened.sameContent(other: latest)); XCTAssertNil(reopened.pending)
        let trace: [String: Any] = ["trace_id": "c1-original-owner-overlap-v1", "max_objects": 2,
            "held_native_declared_bytes": nativeBytes, "active_input_declared_bytes": inputBytes,
            "history_declared_bytes_at_overlap": historyBytes,
            "old_flight_declared_bytes": old.retainedByteCharge, "new_latest_declared_bytes": middle.retainedByteCharge,
            "capacity_refused_without_mutation": true, "active_input_survived_retirement_refusal": true,
            "latest_file_preserved_after_old_ack": true, "provider_release_required_for_worker_stop": true,
            "final_strokes": 2, "ledger_drained": ledger.isDrained, "native_drained": model.inkChargedBytes == 0,
            "worker_stopped": model.ownerRetirementStatus.workerStopped, "physical_heap_measured": false,
            "unified_peak_admission_verified": false]
        let attachment = XCTAttachment(data: try JSONSerialization.data(withJSONObject: trace, options: [.sortedKeys]), uniformTypeIdentifier: "public.json")
        attachment.name = "notecore-original-owner-overlap.json"; attachment.lifetime = .keepAlways; add(attachment)
        if finished && testRun?.failureCount == 0 { try FileManager.default.removeItem(at: directory) }
    }
    @MainActor func testOwnerReferenceDropKeepsProviderUntilOriginalRetirement() async throws {
        var fixture: (PreviewModel, InkUIView)? = try preview()
        var model: PreviewModel? = fixture?.0
        var view: InkUIView? = fixture?.1; fixture = nil
        weak var observer = model
        let identity = ObjectIdentifier(try XCTUnwrap(model))
        _ = viewImage(try XCTUnwrap(view))
        try await eventually { (model?.inkFramePublications ?? 0) > 0 && model?.ownerRetirementStatus.pendingWrites == 0 }
        var heldProvider: CGDataProvider?
        try model?.retainInkSourceForTesting { heldProvider = $0 }
        XCTAssertNotNil(heldProvider)
        model = nil
        // Yield beyond delivery/ACK, without interpreting elapsed time as a release receipt.
        await Task.yield()
        model = try XCTUnwrap(observer)
        XCTAssertEqual(ObjectIdentifier(model!), identity)
        XCTAssertGreaterThan(model?.ownerRetirementStatus.renderBytes ?? 0, 0)
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertTrue(status.workerStopped); XCTAssertEqual(status.renderBytes, 0); finished = true
        }, .started)
        NativeInkCanvas.dismantleUIView(try XCTUnwrap(view), coordinator: ())
        view = nil; model = nil
        XCTAssertNotNil(observer); XCTAssertFalse(finished)
        XCTAssertGreaterThan(observer?.ownerRetirementStatus.renderBytes ?? 0, 0)
        heldProvider = nil
        try await eventually { finished && observer == nil }
    }
    @MainActor func testRetiringOwnerKeepsUnknownUntilReadOnlyReleaseReconciliation() async throws {
        var releaseCalls = 0
        var fixture: (PreviewModel, InkUIView)? = try preview(release: { after in
            releaseCalls += 1
            if after { throw AppleBrushImageFailureExperiment.copy }
        })
        var model: PreviewModel? = fixture?.0
        var view: InkUIView? = fixture?.1; fixture = nil
        weak var observer = model
        _ = viewImage(try XCTUnwrap(view))
        try await eventually { (model?.inkFramePublications ?? 0) > 0 }
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertEqual(status.renderBytes, 0); XCTAssertTrue(status.workerStopped); finished = true
        }, .started)
        view = nil; model = nil
        let attempted = releaseCalls
        XCTAssertGreaterThan(attempted, 0); XCTAssertFalse(finished); XCTAssertNotNil(observer)
        var reconciled = false
        try await eventually { reconciled = observer?.reconcileInkRelease() ?? false; return reconciled }
        XCTAssertEqual(releaseCalls, attempted) // Reconciliation cannot repeat destructive cleanup.
        try await eventually { finished && observer == nil }
    }
    @MainActor func testRetiringOwnerSurvivesExternalProviderUntilRealReleaseAndWorkerStop() async throws {
        var fixture: (PreviewModel, InkUIView)? = try preview()
        var model: PreviewModel? = fixture?.0
        var view: InkUIView? = fixture?.1; fixture = nil
        weak var observer = model
        _ = viewImage(try XCTUnwrap(view))
        try await eventually { (model?.inkFramePublications ?? 0) > 0 }
        var heldProvider: CGDataProvider?
        try model?.retainInkSourceForTesting { heldProvider = $0 }
        XCTAssertNotNil(heldProvider)
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertEqual(status.phase, .retired); XCTAssertTrue(status.workerStopped)
            XCTAssertEqual(status.renderBytes, 0); finished = true
        }, .started)
        NativeInkCanvas.dismantleUIView(try XCTUnwrap(view), coordinator: ())
        view = nil; model = nil
        XCTAssertNotNil(observer); XCTAssertFalse(finished)
        XCTAssertGreaterThan(observer?.ownerRetirementStatus.renderBytes ?? 0, 0)
        heldProvider = nil // The real CG provider callback must settle the original permit.
        try await eventually { finished && observer == nil }
    }
    @MainActor func testRetiringOwnerAcknowledgesLateWorkerAndFinishesQueuedSaveBeforeRelease() async throws {
        let started = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        defer { release.signal() }
        var fixture: (PreviewModel, InkUIView)? = try preview(before: {
            started.signal()
            guard release.wait(timeout: .now()+8) == .success else { throw AppleBrushImageFailureExperiment.copy }
        })
        var model: PreviewModel? = fixture?.0
        var view: InkUIView? = fixture?.1; fixture = nil
        weak var observer = model
        _ = viewImage(try XCTUnwrap(view))
        try await eventually { started.wait(timeout: .now()) == .success }
        var finished = false
        XCTAssertEqual(model?.beginOwnerRetirement { status in
            XCTAssertTrue(status.workerStopped); XCTAssertEqual(status.pendingWrites, 0)
            XCTAssertEqual(status.renderBytes, 0); finished = true
        }, .started)
        view = nil; model = nil
        XCTAssertNotNil(observer); XCTAssertFalse(finished)
        release.signal()
        try await eventually { finished && observer == nil }
    }
    @MainActor private func preview(before: @escaping () throws -> Void = {},
        release: @escaping (Bool) throws -> Void = { _ in }
    ) throws -> (PreviewModel, InkUIView) {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-ink-host-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let model = PreviewModel(directory: directory, beforeInkCompute: before, inkReleaseBoundary: release)
        model.create()
        let note = try XCTUnwrap(model.current)
        XCTAssertTrue(note.setPaper(width: 200, height: 200, paper: .blank))
        for color: UInt32 in [0x80ff0000, 0x800000ff] {
            XCTAssertTrue(note.selectPen(argb: Int32(bitPattern: color), width: 10, kind: .monoline))
            XCTAssertTrue(note.beginStroke(x: 50, y: 40, pressure: 1, timeMicros: 0))
            XCTAssertTrue(note.endStroke(x: 50, y: 40, pressure: 1, timeMicros: 1))
        }
        model.changed()
        let view = InkUIView(note: note); view.renderModel = model; view.contentScaleFactor = 1
        view.frame = CGRect(x: 0, y: 0, width: 200, height: 200); view.layoutIfNeeded()
        return (model, view)
    }
    @MainActor private func viewImage(_ view: InkUIView) -> CGImage {
        let format = UIGraphicsImageRendererFormat(); format.scale = 1; format.preferredRange = .standard
        return UIGraphicsImageRenderer(size: view.bounds.size, format: format).image { _ in view.draw(view.bounds) }.cgImage!
    }
    private func pixel(_ image: CGImage, _ x: Int, _ y: Int) throws -> [Int] {
        let context = try XCTUnwrap(CGContext(data: nil, width: image.width, height: image.height,
            bitsPerComponent: 8, bytesPerRow: image.width * 4, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return (0..<4).map { Int(bytes[(y * image.width + x) * 4 + $0]) }
    }
    @MainActor private func eventually(timeout: TimeInterval = 10, _ condition: () -> Bool) async throws {
        let until = Date().addingTimeInterval(timeout)
        var success = condition()
        while !success && Date() < until {
            try await Task.sleep(nanoseconds: 10_000_000); success = condition()
        }
        XCTAssertTrue(success)
    }

    @MainActor func testOriginalDensePageYieldsForSaveAndPublishesOnlyCompleteProvider() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-staged-host-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let computeStarted = DispatchSemaphore(value: 0), resumeCompute = DispatchSemaphore(value: 0)
        let writeStarted = DispatchSemaphore(value: 0), resumeWrite = DispatchSemaphore(value: 0)
        defer { resumeCompute.signal(); resumeWrite.signal() }
        let model = PreviewModel(directory: directory, beforeInkCompute: {
            computeStarted.signal()
            guard resumeCompute.wait(timeout: .now() + 8) == .success else { throw AppleBrushImageFailureExperiment.copy }
        }, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite {
                writeStarted.signal()
                _ = resumeWrite.wait(timeout: .now() + 8)
            }
        })
        var encoded = "NCPREVIEW\t2\nD\tdense-apple-staged\tDense\t1\t257\t1\nG\tfirst\tink\t160\t160\tBLANK\t1\n"
        for index in 0..<257 {
            let x = 8 + (index % 17) * 8, y = 12 + (index / 17) * 8
            encoded += "S\tstaged-\(index)\tink\t1\tMONOLINE\t1\t-16777216\t4\t1\t1\t0\t0\t1\t0\t0\nP\t\(x)\t\(y)\t1\t0\n"
        }
        let root = try PagedPreviewCodec.shared.decode(text: encoded + "END\n")
        try model.adopt(root, persisted: false)
        let note = try XCTUnwrap(model.current)
        let expected = note.captureRecovery(), documentId = note.documentId
        let view = InkUIView(note: note); view.renderModel = model; view.contentScaleFactor = 1
        view.frame = CGRect(x: 0, y: 0, width: 160, height: 160); view.layoutIfNeeded()
        let fallback = viewImage(view)
        try await eventually { computeStarted.wait(timeout: .now()) == .success }
        XCTAssertTrue(model.save())
        resumeCompute.signal()
        try await eventually { writeStarted.wait(timeout: .now()) == .success }
        XCTAssertEqual(model.inkFramePublications, 0)
        XCTAssertGreaterThan(model.inkChargedBytes, 0)
        resumeWrite.signal()
        try await eventually { model.inkFramePublications == 1 && model.ownerRetirementStatus.pendingWrites == 0 }
        let committed = viewImage(view)
        XCTAssertGreaterThan(model.inkFrameDraws, 0)
        for (x, y) in [(8, 12), (136, 124), (4, 7)] {
            let expected = try pixel(fallback, x, y), actual = try pixel(committed, x, y)
            for channel in 0..<4 { XCTAssertLessThanOrEqual(abs(expected[channel] - actual[channel]), 2) }
        }
        NativeInkCanvas.dismantleUIView(view, coordinator: ())
        try await eventually { model.inkChargedBytes == 0 }
        model.close(); XCTAssertNil(model.current)
        model.open(documentId)
        try await eventually { model.current?.totalStrokeCount == 257 }
        XCTAssertTrue(try XCTUnwrap(model.current).captureRecovery().sameContent(other: expected))
        model.close()
    }

    private func densePrefix() -> (DocumentRoot, String) {
        // The integer zigzag from generate_scale_fixtures.py is binary exact. Pin the
        // little-endian payload digest used by the Android host trace to detect drift.
        let count = 1900
        var payload = Data(capacity: count * 100 * 28)
        func append<T: FixedWidthInteger>(_ value: T) {
            var bits = value.littleEndian
            withUnsafeBytes(of: &bits) { payload.append(contentsOf: $0) }
        }
        let layer = LayerId(value: "ink")
        let brush = BrushSpec(kind: .monoline, algorithmVersion: 1, width: 4, argb: Int32(bitPattern: 0xff395284))
        let identity = Affine2D(a: 1, b: 0, c: 0, d: 1, tx: 0, ty: 0)
        let strokes = (0..<count).map { id in
            let xs = KotlinDoubleArray(size: 100), ys = KotlinDoubleArray(size: 100)
            let pressures = KotlinFloatArray(size: 100), times = KotlinLongArray(size: 100)
            for sample in 0..<100 {
                let zigzag = sample % 64 < 32 ? sample % 32 : 63 - sample % 64
                let x = Double((id % 10) * 2) + Double(sample) / 4
                let y = Double((id / 10) * 2) + Double(zigzag) / 4
                let pressure = Float(8 + sample % 16) / 32
                let time = Int64(sample) * 4167
                let index = Int32(sample)
                xs.set(index: index, value: x); ys.set(index: index, value: y)
                pressures.set(index: index, value: pressure); times.set(index: index, value: time)
                append(x.bitPattern); append(y.bitPattern); append(pressure.bitPattern); append(time)
            }
            let samples = StrokeSamples.companion.doCopyOf(xs: xs, ys: ys, pressures: pressures, timesMicros: times)
            return StrokeObject(id: ObjectId(value: "s2-\(id)"), objectRevision: 1, layerId: layer,
                brush: brush, samples: samples, transform: identity)
        }
        let scene = SceneSnapshot.companion.restored(id: SceneId(value: "dense-apple-prefix"), revision: 1, objects: strokes)
        let page = PageDescriptor(id: PageId(value: "page"), layerId: layer, width: 595, height: 2400,
            paper: .blank, contentRevision: 1)
        let digest = SHA256.hash(data: payload).map { String(format: "%02x", $0) }.joined()
        return (DocumentRoot.companion.compose(title: "Dense admission probe", scene: scene, pages: [page]), digest)
    }

    @MainActor func testOriginalWindowRendersAndReopensTheSameDensePrefixAsAndroid() async throws {
        let (root, digest) = densePrefix()
        XCTAssertEqual(digest, "fb28b957ec5bf9bf02748752b4d756c2d6c885a8796c45d6023cd078013ee6e1")
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-s2-prefix-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let computeStarted = DispatchSemaphore(value: 0), resumeCompute = DispatchSemaphore(value: 0)
        let writeStarted = DispatchSemaphore(value: 0), resumeWrite = DispatchSemaphore(value: 0)
        let model = PreviewModel(directory: directory, beforeInkCompute: {
            computeStarted.signal()
            guard resumeCompute.wait(timeout: .now() + 20) == .success else { throw AppleBrushImageFailureExperiment.copy }
        }, observeWriteBoundary: { boundary in
            if boundary == .beforeAtomicWrite {
                writeStarted.signal()
                _ = resumeWrite.wait(timeout: .now() + 20)
            }
        })
        try model.adopt(root, persisted: false)
        let note = try XCTUnwrap(model.current)
        XCTAssertEqual(note.totalStrokeCount, 1900)
        let reference = note.captureRecovery()
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive })
        let previousWindow = scene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: scene)
        let controller = UIViewController()
        window.rootViewController = controller
        let view = InkUIView(note: note); view.renderModel = model
        view.frame = CGRect(x: 0, y: 0, width: 1024, height: 768)
        controller.view.addSubview(view)
        window.makeKeyAndVisible()
        view.contentScaleFactor = 1
        view.layoutIfNeeded(); view.setNeedsDisplay()
        defer {
            resumeCompute.signal(); resumeWrite.signal()
            NativeInkCanvas.dismantleUIView(view, coordinator: ())
            window.isHidden = true; previousWindow?.makeKey()
            model.close()
        }

        try await eventually { computeStarted.wait(timeout: .now()) == .success }
        let x = Int(view.viewport.offsetX + 12.5 * view.viewport.scale)
        let y = Int(view.viewport.offsetY + 103.25 * view.viewport.scale)
        let oracle = viewImage(view)
        let ink = try pixel(oracle, x, y)
        let blank = try pixel(oracle, x + 80, y)
        XCTAssertNotEqual(ink, blank)
        XCTAssertTrue(model.save())
        resumeCompute.signal()
        try await eventually { writeStarted.wait(timeout: .now()) == .success }
        XCTAssertEqual(model.inkFramePublications, 0)
        let held = model.inkChargedBytes
        XCTAssertGreaterThan(held, 0)
        let resumed = DispatchTime.now().uptimeNanoseconds
        print("NOTECORE_S2_PREFIX_START pid=\(ProcessInfo.processInfo.processIdentifier)")
        resumeWrite.signal()
        // Debug simulators can run this workload much slower than the target devices.
        try await eventually(timeout: 75) { model.inkFramePublications == 1 && model.inkFrameDraws > 0 &&
            model.ownerRetirementStatus.pendingWrites == 0 }
        guard model.inkFramePublications == 1, model.inkFrameDraws > 0 else { return }
        let elapsed = DispatchTime.now().uptimeNanoseconds - resumed
        let published = model.inkChargedBytes
        let providerDigest = try autoreleasepool {
            var digest: String?
            try model.retainInkSourceForTesting { provider in
                if let bytes = provider.data {
                    digest = SHA256.hash(data: bytes as Data).map { String(format: "%02x", $0) }.joined()
                }
            }
            return try XCTUnwrap(digest)
        }
        XCTAssertEqual(providerDigest, "0236c5a1dd9e30ed4f9e061b72ccabab182dc2a39a00809d13dab0a6936b80c3")
        let frame = viewImage(view)
        for (px, expected) in [(x, ink), (x + 80, blank)] {
            let actual = try pixel(frame, px, y)
            for channel in 0..<4 { XCTAssertLessThanOrEqual(abs(expected[channel] - actual[channel]), 8) }
        }
        NativeInkCanvas.dismantleUIView(view, coordinator: ())
        try await eventually { model.inkChargedBytes == 0 }
        model.close()
        model.open(note.documentId)
        try await eventually { model.current?.totalStrokeCount == 1900 }
        XCTAssertTrue(try XCTUnwrap(model.current).captureRecovery().sameContent(other: reference))
        print("NOTECORE_S2_PREFIX digest=\(digest) strokes=1900 points=190000 viewport=1024x768 " +
            "sample=\(x),\(y) fallback=\(ink) final=\(try pixel(frame,x,y)) blank=\(blank) " +
            "afterWriteReleaseNs=\(elapsed) held=\(held) published=\(published) released=\(model.inkChargedBytes) " +
            "providerSha256=\(providerDigest)")
    }

    @MainActor func testPreviewUIViewConsumesSharedFrameThenDetachKeepsStorageUsable() async throws {
        let (model, view) = try preview()
        let note = view.note, id = note.documentId
        let before = viewImage(view)
        XCTAssertEqual(model.inkRejectedTargets, 0)
        try await eventually { model.inkFramePublications > 0 }
        let after = viewImage(view)
        XCTAssertGreaterThan(model.inkFrameDraws, 0)
        let expected = try pixel(before, 50, 40), actual = try pixel(after, 50, 40)
        for i in 0..<4 { XCTAssertLessThanOrEqual(abs(expected[i] - actual[i]), 2) }
        XCTAssertLessThan(actual[1], 100); XCTAssertGreaterThan(actual[2], 170)
        XCTAssertEqual(try pixel(after, 50, 160), [255,255,255,255]) // Detect upside-down image.
        XCTAssertTrue(note.selectPen(argb: Int32(bitPattern: 0x8000ff00), width: 10, kind: .monoline))
        XCTAssertTrue(note.beginStroke(x: 50, y: 40, pressure: 1, timeMicros: 2))
        XCTAssertTrue(note.endStroke(x: 50, y: 40, pressure: 1, timeMicros: 3))
        model.changed()
        let previous = model.inkFramePublications
        let pending = try pixel(viewImage(view), 50, 40) // Complete canonical fallback while pending.
        try await eventually { model.inkFramePublications > previous }
        let committed = try pixel(viewImage(view), 50, 40)
        for i in 0..<4 { XCTAssertLessThanOrEqual(abs(pending[i] - committed[i]), 2) }
        XCTAssertGreaterThan(committed[1], actual[1]) // New green object appears exactly once.
        NativeInkCanvas.dismantleUIView(view, coordinator: ())
        try await eventually { !model.inkOwnerRetained }; XCTAssertEqual(model.inkChargedBytes, 0)
        XCTAssertTrue(note.selectPen(argb: -16777216, width: 2, kind: .monoline))
        XCTAssertTrue(note.beginStroke(x: 100, y: 80, pressure: 1, timeMicros: 2))
        XCTAssertTrue(note.endStroke(x: 100, y: 80, pressure: 1, timeMicros: 3))
        model.changed(); model.close(); XCTAssertNil(model.current)
        model.open(id); try await eventually { model.current != nil }
        XCTAssertEqual(model.current?.totalStrokeCount, 4) // Render close must not stop shared file worker.
        model.close()
    }
    @MainActor func testPreviewViewDisappearsWhileRenderRunsAndModelAcknowledgesAfterClose() async throws {
        let started = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        defer { release.signal() }
        var captured: (PreviewModel, InkUIView)? = try preview(before: {
            started.signal(); guard release.wait(timeout: .now()+8) == .success else { throw AppleBrushImageFailureExperiment.copy }
        })
        let model = try XCTUnwrap(captured).0
        weak var goneView = captured?.1
        var view: InkUIView? = captured?.1; captured = nil
        _ = viewImage(try XCTUnwrap(view))
        try await eventually { started.wait(timeout: .now()) == .success }
        let held = model.inkChargedBytes; XCTAssertGreaterThan(held, 0)
        NativeInkCanvas.dismantleUIView(try XCTUnwrap(view), coordinator: ())
        view = nil; XCTAssertNil(goneView); model.close(); XCTAssertNil(model.current)
        XCTAssertTrue(model.inkOwnerRetained); XCTAssertEqual(model.inkChargedBytes, held)
        release.signal()
        try await eventually { !model.inkOwnerRetained }
        XCTAssertEqual(model.inkChargedBytes, 0)
    }
    @MainActor func testPreviewUnknownReleaseStaysWithModelUntilReadOnlyReconciliation() async throws {
        var calls = 0
        let (model, view) = try preview(release: { after in
            calls += 1; if after { throw AppleBrushImageFailureExperiment.copy }
        })
        _ = viewImage(view); try await eventually { model.inkFramePublications > 0 }
        _ = viewImage(view)
        NativeInkCanvas.dismantleUIView(view, coordinator: ())
        let held = model.inkChargedBytes, attempted = calls
        XCTAssertGreaterThan(held, 0); XCTAssertTrue(model.inkOwnerRetained)
        model.close(); XCTAssertEqual(calls, attempted); XCTAssertEqual(model.inkChargedBytes, held)
        XCTAssertTrue(model.reconcileInkRelease()); XCTAssertEqual(calls, attempted)
        XCTAssertEqual(model.inkChargedBytes, 0); XCTAssertFalse(model.inkOwnerRetained)
    }
    @MainActor func testPreviewPageViewportAndSizeChangeUseCompleteFallbackBeforeNewFrame() async throws {
        let (model, view) = try preview()
        let note = view.note
        _ = viewImage(view); try await eventually { model.inkFramePublications > 0 }
        _ = viewImage(view); let drawn = model.inkFrameDraws
        XCTAssertTrue(note.insertPage()); model.changed(); view.refreshPage()
        XCTAssertEqual(try pixel(viewImage(view), 50, 40), [255,255,255,255])
        XCTAssertEqual(model.inkFrameDraws, drawn) // Old-page image cannot draw before new ACK.
        let first = model.inkFramePublications
        try await eventually { model.inkFramePublications > first }
        _ = viewImage(view)
        view.viewport.gesture(oldX: 100, oldY: 100, newX: 90, newY: 90, ratio: 1.5)
        let beforeZoom = model.inkFrameDraws
        _ = viewImage(view); XCTAssertEqual(model.inkFrameDraws, beforeZoom)
        view.frame = CGRect(x: 0, y: 0, width: 180, height: 250); view.layoutIfNeeded()
        _ = viewImage(view)
        model.flushForBackground()
        try await eventually { !model.inkOwnerRetained }
        XCTAssertEqual(model.inkChargedBytes, 0)
        model.resumeFromBackground(); _ = viewImage(view)
        let resume = model.inkFramePublications
        try await eventually { model.inkFramePublications > resume }
        _ = viewImage(view); model.close()
        try await eventually { !model.inkOwnerRetained }
    }
    @MainActor func testSweptWorkerDiscardsObsoleteRasterAndWaitsForProviderRelease() async throws {
        let points = (0...256).map { i in
            "P\t\(4.0 + Double(min(i, 256 - i)) / 8.0)\t8\t1\t\(i)\n"
        }.joined()
        let text = "NCPREVIEW\t2\nD\tswept-image\tSwept\t1\t1\t1\nG\tfirst\tink\t32\t16\tBLANK\t1\n" +
            "S\tretrace\tink\t1\tHIGHLIGHTER\t1\t-1\t8\t257\t1\t0\t0\t1\t0\t0\n" + points + "END\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let stroke = try XCTUnwrap(root.scene.objects().first)
        let initial = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision,
            viewportVersion: 1, sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 1)
        let current = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision,
            viewportVersion: 2, sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 2)
        let adapter = try AppleBrushRenderExperiment(frame: initial, layer: stroke.layerId)
        defer { try? adapter.close() }
        var permit = false
        let old = try XCTUnwrap(adapter.submitSwept(stroke: stroke, frame: initial, originX: 0, originY: 0,
            width: 32, height: 16, pixelSize: 1, nativeAllowance: 4096, permitDelivery: { permit }))
        try await ready(adapter)
        XCTAssertEqual(try adapter.drain(), [])
        XCTAssertEqual(adapter.chargedBytes, old.job.peakBytes)
        try adapter.expect(current, layer: stroke.layerId)
        permit = true
        XCTAssertTrue(try adapter.retry(old))
        XCTAssertEqual(try adapter.drain(), ["DISCARDED"])
        XCTAssertEqual(adapter.chargedBytes, 0)
        XCTAssertNil(adapter.owner.borrowNative(job: old.job))

        let active = try XCTUnwrap(adapter.submitSwept(stroke: stroke, frame: current, originX: 0, originY: 0,
            width: 32, height: 16, pixelSize: 1, nativeAllowance: 4096))
        try await ready(adapter)
        XCTAssertEqual(try adapter.drain(), ["PUBLISHED"])
        var ownerNotified = false
        guard case .ready(let holder) = try AppleBrushImageExperiment.create(adapter, active, trackedSource: true,
            onSourceRelease: { XCTAssertTrue(Thread.isMainThread); ownerNotified = true })
        else { return XCTFail("Swept provider missing") }
        nonisolated(unsafe) var retained: CGDataProvider?
        try holder.retainSourceForTesting { retained = $0 }
        XCTAssertNotNil(retained)
        let target = try XCTUnwrap(CGContext(data: nil, width: 32, height: 16, bitsPerComponent: 8,
            bytesPerRow: 128, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
        XCTAssertTrue(try holder.drawUIKit(target, in: CGRect(x: 0, y: 0, width: 32, height: 16)))
        let bytes = try XCTUnwrap(target.data).assumingMemoryBound(to: UInt8.self)
        XCTAssertEqual(bytes[(8 * 32 + 16) * 4 + 3], 127)
        XCTAssertEqual(holder.rowStorageUpperBytes, 2048)

        try await stop(adapter)
        XCTAssertFalse(try holder.close())
        XCTAssertEqual(adapter.chargedBytes, 6144)
        XCTAssertFalse(adapter.isDrained)
        XCTAssertFalse(try holder.drawUIKit(target, in: .zero))
        await withCheckedContinuation { continuation in
            DispatchQueue.global().async { retained = nil; continuation.resume() }
        }
        try await eventually { holder.released && ownerNotified }
        XCTAssertTrue(adapter.isDrained)
        XCTAssertEqual(adapter.chargedBytes, 0)
    }
    @MainActor func testProviderRetentionDelaysReleaseAndForeignCallbackSettlesOnlyOnOwner() async throws {
        let (frame, stroke) = try fixture()
        let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame))
        try await ready(a); _ = try a.drain()
        var ownerNotified = false
        guard case .ready(let holder) = try AppleBrushImageExperiment.create(a, item, trackedSource: true,
            onSourceRelease: { XCTAssertTrue(Thread.isMainThread); ownerNotified = true }) else { return XCTFail("provider holder") }
        nonisolated(unsafe) var retained: CGDataProvider?
        try holder.retainSourceForTesting { retained = $0 }
        XCTAssertNotNil(retained)
        let context = try bitmap()
        XCTAssertTrue(try holder.drawUIKit(context, in: CGRect(x: 0, y: 0, width: 64, height: 32)))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        XCTAssertTrue((0..<2048).contains { bytes[$0 * 4 + 3] > 0 })
        try await stop(a)
        XCTAssertFalse(try holder.close()); XCTAssertFalse(holder.released)
        XCTAssertEqual(a.chargedBytes, 24576); XCTAssertFalse(a.isDrained)
        XCTAssertFalse(try holder.drawUIKit(context, in: .zero))
        XCTAssertFalse(try holder.close()) // No destructive retry and no timer-based release.
        await withCheckedContinuation { continuation in
            DispatchQueue.global().async { retained = nil; continuation.resume() }
        }
        try await eventually { holder.released && ownerNotified }
        XCTAssertTrue(a.isDrained); XCTAssertEqual(a.chargedBytes, 0)
    }
    @MainActor func testPreviewRetainedProviderSurvivesCloseAndBlocksNewPoolUntilCallback() async throws {
        let (model, oldView) = try preview()
        _ = viewImage(oldView); try await eventually { model.inkFramePublications > 0 }
        _ = viewImage(oldView)
        nonisolated(unsafe) var retained: CGDataProvider?
        try model.retainInkSourceForTesting { retained = $0 }
        XCTAssertNotNil(retained)
        NativeInkCanvas.dismantleUIView(oldView, coordinator: ())
        model.close()
        XCTAssertTrue(model.inkOwnerRetained); let held = model.inkChargedBytes; XCTAssertGreaterThan(held, 0)
        model.create()
        let next = InkUIView(note: try XCTUnwrap(model.current)); next.renderModel = model; next.contentScaleFactor = 1
        next.frame = oldView.frame; next.layoutIfNeeded()
        let publications = model.inkFramePublications
        _ = viewImage(next)
        XCTAssertEqual(model.inkFramePublications, publications); XCTAssertEqual(model.inkChargedBytes, held)
        await withCheckedContinuation { continuation in
            DispatchQueue.global().async { retained = nil; continuation.resume() }
        }
        try await eventually { model.inkChargedBytes == 0 }
        _ = viewImage(next)
        try await eventually { model.inkFramePublications > publications }
        _ = viewImage(next); model.close()
        try await eventually { !model.inkOwnerRetained }
        XCTAssertEqual(model.inkChargedBytes, 0)
    }
    @MainActor func testProviderUnknownReconciliationRequiresRealReleaseReceipt() async throws {
        let (frame, stroke) = try fixture()
        let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame))
        try await ready(a); _ = try a.drain()
        guard case .ready(let holder) = try AppleBrushImageExperiment.create(a, item, trackedSource: true,
            releaseBoundary: { if $0 { throw AppleBrushImageFailureExperiment.copy } }) else { return XCTFail("provider holder") }
        var retained: CGDataProvider?
        try holder.retainSourceForTesting { retained = $0 }
        try await stop(a)
        XCTAssertFalse(try holder.close()); XCTAssertFalse(try holder.reconcileReleased())
        XCTAssertEqual(a.chargedBytes, 24576)
        retained = nil
        XCTAssertNil(retained)
        // Actual provider callback alone must not override UNKNOWN.
        await Task.yield()
        XCTAssertFalse(holder.released); XCTAssertEqual(a.chargedBytes, 24576)
        XCTAssertTrue(try holder.reconcileReleased()); XCTAssertTrue(a.isDrained)
        XCTAssertEqual(a.chargedBytes, 0)
    }
    private func fixture() throws -> (FrameToken, StrokeObject) {
        let text = "NCPREVIEW\t2\nD\timage-page\tImage\t1\t1\t1\nG\tfirst\tink\t400\t400\tBLANK\t1\nS\tnative-image\tink\t1\tMONOLINE\t1\t-869046631\t7\t4\t1\t0\t0\t1\t0\t0\nP\t4\t10\t1\t0\nP\t16\t21\t0.25\t1\nP\t28\t11\t1\t2\nP\t4\t10\t1\t3\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let s = try XCTUnwrap(root.scene.objects().first)
        let stroke = StrokeObject(id: s.id, objectRevision: s.objectRevision, layerId: s.layerId,
            brush: BrushSpec(kind: .highlighter, algorithmVersion: 1, width: 7, argb: Int32(bitPattern: 0xcc336699)),
            samples: s.samples, transform: s.transform)
        return (FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision, viewportVersion: 1,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 1), stroke)
    }
    @MainActor private func ready(_ a: AppleBrushRenderExperiment) async throws {
        let until = Date().addingTimeInterval(8)
        while Date() < until {
            if try a.executor.status().entries.first?.stage == .ready { return }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTFail("Existing Swift worker did not produce a result")
    }
    @MainActor private func stopped(_ a: AppleBrushRenderExperiment) async throws {
        let until = Date().addingTimeInterval(8)
        while !(try a.executor.status().workerStopped) && Date() < until {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertTrue(try a.executor.status().workerStopped)
    }
    @MainActor private func stop(_ a: AppleBrushRenderExperiment) async throws {
        try a.close(); try await stopped(a)
    }
    private func bitmap() throws -> CGContext {
        try XCTUnwrap(CGContext(data: nil, width: 64, height: 32, bitsPerComponent: 8, bytesPerRow: 256,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
    }
    @MainActor func testMultiTileFrameCopiesEntireNativeImageAndClosesAfterHeldReader() async throws {
        let text = "NCPREVIEW\t2\nD\timage-page\tFrame\t1\t2\t1\nG\tfirst\tink\t400\t400\tBLANK\t1\n" +
            "S\tframe-red\tink\t1\tMONOLINE\t1\t-2130771968\t10\t2\t1\t0\t0\t1\t0\t0\nP\t0\t128\t1\t0\nP\t200\t128\t1\t1\n" +
            "S\tframe-blue\tink\t1\tMONOLINE\t1\t-2147483393\t10\t2\t1\t0\t0\t1\t0\t0\nP\t0\t128\t1\t0\nP\t200\t128\t1\t1\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let layer = try XCTUnwrap(root.scene.objects().first).layerId
        let frame = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision, viewportVersion: 1,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 1)
        let a = try AppleBrushRenderExperiment(frame: frame, layer: layer, totalBytes: 2097152, residentBytes: 1048576)
        let item = try XCTUnwrap(a.submitPage(scene: root.scene, frame: frame, layer: layer,
            originX: 0, originY: 0, width: 130, height: 130, pixelSize: 1,
            nativeAllowance: 135200, workingBytes: 1048576))
        try await ready(a); XCTAssertEqual(a.chargedBytes, item.job.peakBytes)
        XCTAssertEqual(try a.drain(), ["PUBLISHED"])
        guard case .ready(let image) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("Frame image missing") }
        let target = try XCTUnwrap(CGContext(data: nil, width: 130, height: 130, bitsPerComponent: 8, bytesPerRow: 520,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
        XCTAssertEqual(image.rowStorageUpperBytes, 135200)
        XCTAssertTrue(try image.draw(target, in: CGRect(x: 0, y: 0, width: 130, height: 130)))
        let bytes = try XCTUnwrap(target.data).assumingMemoryBound(to: UInt8.self)
        for y in 127...129 { for x in 127...129 {
            let p = (y * 130 + x) * 4
            XCTAssertEqual(Int(bytes[p]), 64); XCTAssertEqual(Int(bytes[p+1]), 0)
            XCTAssertEqual(Int(bytes[p+2]), 128); XCTAssertEqual(Int(bytes[p+3]), 192)
        } }
        try await stop(a); XCTAssertFalse(a.isDrained); XCTAssertEqual(a.chargedBytes, 202800)
        XCTAssertTrue(try image.close()); XCTAssertTrue(a.isDrained); XCTAssertEqual(a.chargedBytes, 0)
    }
    @MainActor func testCompleteCanonicalPageCompositesBeforeAckAndDrainsHeldImage() async throws {
        let text = "NCPREVIEW\t2\nD\timage-page\tPage\t1\t2\t1\nG\tfirst\tink\t400\t400\tBLANK\t1\n" +
            "S\tpage-red\tink\t1\tMONOLINE\t1\t-2130771968\t10\t1\t1\t0\t0\t1\t0\t0\nP\t8\t12\t1\t0\n" +
            "S\tpage-blue\tink\t1\tMONOLINE\t1\t-2147483393\t10\t1\t1\t0\t0\t1\t0\t0\nP\t8\t12\t1\t0\nEND\n"
        let root = try PagedPreviewCodec.shared.decode(text: text)
        let layer = try XCTUnwrap(root.scene.objects().first).layerId
        let frame = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision, viewportVersion: 1,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 1)
        let a = try AppleBrushRenderExperiment(frame: frame, layer: layer)
        var deliveries = 0
        let item = try XCTUnwrap(a.submitPage(scene: root.scene, frame: frame, layer: layer,
            permitDelivery: { deliveries += 1; XCTAssertThrowsError(try a.settleAfterDrain()); return deliveries > 1 }))
        try await ready(a); XCTAssertEqual(try a.drain(), []); XCTAssertEqual(a.chargedBytes, item.job.peakBytes)
        XCTAssertTrue(try a.retry(item)); XCTAssertEqual(try a.drain(), ["PUBLISHED"])
        guard case .ready(let image) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("Page image missing") }
        let target = try bitmap()
        XCTAssertTrue(try image.draw(target, in: CGRect(x: 0, y: 0, width: 64, height: 32)))
        let bytes = try XCTUnwrap(target.data).assumingMemoryBound(to: UInt8.self)
        // Image payload row order is preserved in the controlled bitmap target.
        let center = (8 * 64 + 15) * 4
        XCTAssertEqual(Int(bytes[center]), 64); XCTAssertEqual(Int(bytes[center + 1]), 0)
        XCTAssertEqual(Int(bytes[center + 2]), 128); XCTAssertEqual(Int(bytes[center + 3]), 192)
        try await stop(a); XCTAssertFalse(a.isDrained); XCTAssertEqual(a.chargedBytes, 24576)
        XCTAssertFalse(try image.draw(target, in: .zero)); XCTAssertTrue(try image.close())
        XCTAssertTrue(a.isDrained); XCTAssertEqual(a.chargedBytes, 0)
    }
    @MainActor func testSwiftWorkerRendersActualPixelsAndCloseKeepsNativeBudget() async throws {
        let (frame, stroke) = try fixture()
        let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId, totalBytes: 100000)
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame))
        try await ready(a); XCTAssertEqual(a.chargedBytes, item.job.peakBytes)
        XCTAssertEqual(try a.drain(), ["PUBLISHED"]); XCTAssertEqual(a.chargedBytes, 24576)
        // Invalid second execution fails inside Kotlin and becomes UNKNOWN rather than crossing
        // the unannotated ObjC boundary as a host-terminating Kotlin exception.
        XCTAssertTrue(item.job.execute { KotlinBoolean(bool: false) }.outcomeUnknown)
        guard case .ready(let image) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("CGImage missing") }
        guard case .rejected = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("Duplicate native permit") }
        let target = try bitmap(); XCTAssertTrue(try image.draw(target, in: CGRect(x: 0, y: 0, width: 64, height: 32)))
        let bytes = try XCTUnwrap(target.data).assumingMemoryBound(to: UInt8.self)
        var full = 0, partial = 0
        for i in 0..<2048 {
            let alpha = Int(bytes[i * 4 + 3]); if alpha == 51 { full += 1 }; if alpha > 0 && alpha < 51 { partial += 1 }
            for (channel, color) in [51, 102, 153].enumerated() {
                XCTAssertLessThanOrEqual(abs(Int(bytes[i * 4 + channel]) - (color * alpha + 127) / 255), 1)
            }
        }
        XCTAssertGreaterThan(full, 0); XCTAssertGreaterThan(partial, 0)
        XCTAssertNil(try a.submit(stroke: stroke, frame: frame)) // held 24576 blocks another 90320
        try await stop(a); XCTAssertFalse(a.isDrained); XCTAssertEqual(a.chargedBytes, 24576)
        XCTAssertFalse(try image.draw(target, in: .zero)); XCTAssertTrue(try image.close()); XCTAssertTrue(try image.close())
        XCTAssertTrue(a.isDrained); XCTAssertEqual(a.chargedBytes, 0)
    }
    @MainActor func testExactResultRedeliveryAndFrameChangeBeforeAck() async throws {
        let (frame, stroke) = try fixture(); let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        var computes = 0, deliveries = 0
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame, beforeCompute: { computes += 1 },
            permitDelivery: { deliveries += 1; XCTAssertThrowsError(try a.settleAfterDrain()); return deliveries > 1 }))
        try await ready(a); XCTAssertEqual(try a.drain(), []); XCTAssertEqual(a.chargedBytes, item.job.peakBytes)
        let moved = FrameToken(sceneId: frame.sceneId, sceneRevision: frame.sceneRevision, viewportVersion: 2,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 2)
        try a.expect(moved, layer: stroke.layerId); XCTAssertTrue(try a.retry(item))
        XCTAssertEqual(try a.drain(), ["DISCARDED"]); XCTAssertEqual(computes, 1); XCTAssertEqual(deliveries, 2)
        XCTAssertEqual(a.chargedBytes, 0); try await stop(a); XCTAssertTrue(a.isDrained)
    }
    @MainActor func testCancelledQueuedJobAndUnknownComputeRequireAckAndReconciliation() async throws {
        let (frame, stroke) = try fixture(); let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        let release = DispatchSemaphore(value: 0)
        let unknown = try XCTUnwrap(a.submit(stroke: stroke, frame: frame, beforeCompute: {
            _ = release.wait(timeout: .now() + 5); throw AppleBrushImageFailureExperiment.copy
        }))
        let cancelled = try XCTUnwrap(a.submit(stroke: stroke, frame: frame)); try a.cancel(cancelled)
        try a.close(); XCTAssertEqual(a.chargedBytes, unknown.job.peakBytes + cancelled.job.peakBytes)
        release.signal(); try await stopped(a)
        XCTAssertEqual(try a.drain(), ["QUARANTINED", "FAILED"])
        XCTAssertEqual(a.chargedBytes, unknown.job.peakBytes); XCTAssertFalse(a.isDrained)
        XCTAssertTrue(try a.reconcileNoOutput(unknown)); XCTAssertFalse(try a.reconcileNoOutput(unknown)); XCTAssertTrue(a.isDrained)
    }
    @MainActor func testCopyFailureCleanupUnknownReturnsHolderAndNoDestructiveRetry() async throws {
        let (frame, stroke) = try fixture(); let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame)); try await ready(a); _ = try a.drain()
        guard case .rejected = try AppleBrushImageExperiment.create(a, item, afterCopy: { throw AppleBrushImageFailureExperiment.copy }) else {
            return XCTFail("Known cleanup should reject without leaking native permit")
        }
        var calls = 0
        guard case .cleanupRequired(let holder) = try AppleBrushImageExperiment.create(a, item,
            afterCopy: { throw AppleBrushImageFailureExperiment.copy }, releaseBoundary: { after in
                calls += 1; if after { throw AppleBrushImageFailureExperiment.copy }
            }) else { return XCTFail("Must return cleanup responsibility") }
        try await stop(a); XCTAssertEqual(a.chargedBytes, 24576); XCTAssertFalse(a.isDrained)
        XCTAssertFalse(try holder.close()); XCTAssertEqual(calls, 2)
        XCTAssertTrue(try holder.reconcileReleased()); XCTAssertTrue(a.isDrained); XCTAssertEqual(a.chargedBytes, 0)
    }
    @MainActor func testOldImageRejectsDrawAndInsufficientCopyBudgetKeepsPermitFree() async throws {
        let (frame, stroke) = try fixture(); let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame)); try await ready(a); _ = try a.drain()
        guard case .ready(let holder) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("holder") }
        let moved = FrameToken(sceneId: frame.sceneId, sceneRevision: frame.sceneRevision, viewportVersion: 2,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 2)
        try a.expect(moved, layer: stroke.layerId)
        XCTAssertFalse(try holder.draw(try bitmap(), in: .zero)); XCTAssertEqual(a.chargedBytes, 24576)
        XCTAssertTrue(try holder.close()); XCTAssertEqual(a.chargedBytes, 0)
        let small = try XCTUnwrap(a.submit(stroke: stroke, frame: moved, nativeAllowance: 8192))
        try await ready(a); _ = try a.drain()
        guard case .rejected(let reason) = try AppleBrushImageExperiment.create(a, small) else { return XCTFail("budget") }
        XCTAssertEqual(reason, "native-copy-budget")
        let reader = try XCTUnwrap(a.owner.borrowNative(job: small.job))
        var destination = [UInt8](repeating: 0x5a, count: 8192)
        destination.withUnsafeMutableBytes { bytes in
            XCTAssertFalse(a.owner.doCopyNativePixels(reader: reader, destination: NSValue(pointer: bytes.baseAddress),
                                                     byteCount: Int32(bytes.count)))
        }
        XCTAssertTrue(destination.allSatisfy { $0 == 0x5a })
        XCTAssertTrue(a.owner.release(reader: reader, unknown: false))
        try await stop(a); XCTAssertTrue(a.isDrained)
    }
    @MainActor func testForeignThreadCannotReleaseHolderAndThrowingReceiveRedelivers() async throws {
        let (frame, stroke) = try fixture(); let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId)
        var delivery = 0, computes = 0
        let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame, beforeCompute: { computes += 1 }, permitDelivery: {
            delivery += 1; if delivery == 1 { throw AppleBrushImageFailureExperiment.copy }; return true
        }))
        try await ready(a); XCTAssertEqual(try a.drain(), []); XCTAssertEqual(a.chargedBytes, item.job.peakBytes)
        XCTAssertTrue(try a.retry(item)); XCTAssertEqual(try a.drain(), ["PUBLISHED"])
        XCTAssertEqual(computes, 1); XCTAssertEqual(delivery, 2)
        guard case .ready(let holder) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("holder") }
        // Intentional owner-violation probe: close checks the executor before touching image state.
        nonisolated(unsafe) let foreignHolder = holder
        let wrongOwner = await withCheckedContinuation { continuation in
            DispatchQueue.global().async {
                do { _ = try foreignHolder.close(); continuation.resume(returning: false) }
                catch AppleExecutorError.wrongOwner { continuation.resume(returning: true) }
                catch { continuation.resume(returning: false) }
            }
        }
        XCTAssertTrue(wrongOwner); XCTAssertEqual(a.chargedBytes, 24576)
        try await stop(a); XCTAssertTrue(try holder.close()); XCTAssertTrue(a.isDrained)
    }

    @MainActor func testFixedScrollZoomQueueAndHeldReaderTrace() async throws {
        let (frame, stroke) = try fixture()
        let a = try AppleBrushRenderExperiment(frame: frame, layer: stroke.layerId, totalBytes: 210000, maxJobs: 2)
        let traceBegin = DispatchTime.now().uptimeNanoseconds
        let gate = DispatchSemaphore(value: 0), lock = NSLock()
        var starts: [UInt64] = [], admissions: [(UInt64, UInt64)] = [], events: [[String: Any]] = [], copies: [[String: Any]] = []
        var images: [AppleBrushImageExperiment] = []
        defer { gate.signal(); try? a.close(); for image in images { _ = try? image.close() } }
        func event(_ name: String) throws {
            events.append(["event": name, "elapsed_ns": DispatchTime.now().uptimeNanoseconds - traceBegin, "charged": a.chargedBytes, "retired": a.owner.retiredBytes,
                "executor": try a.executor.status().chargedBytes])
        }
        func submit(_ frame: FrameToken, x: Double, scale: Double, blocked: Bool = false) throws -> AppleBrushDispatchExperiment {
            let begin = DispatchTime.now().uptimeNanoseconds
            let item = try XCTUnwrap(a.submit(stroke: stroke, frame: frame, originX: x, pixelSize: scale, beforeCompute: {
                let start = DispatchTime.now().uptimeNanoseconds
                lock.lock(); starts.append(start); lock.unlock()
                if blocked { precondition(gate.wait(timeout: .now() + 5) == .success) }
            }))
            admissions.append((begin, DispatchTime.now().uptimeNanoseconds)); return item
        }
        func copy(_ item: AppleBrushDispatchExperiment) throws {
            let begin = DispatchTime.now().uptimeNanoseconds
            guard case .ready(let image) = try AppleBrushImageExperiment.create(a, item) else { return XCTFail("trace image") }
            copies.append(["elapsed_ns": DispatchTime.now().uptimeNanoseconds - begin,
                "row_storage_upper_bytes": image.rowStorageUpperBytes]); images.append(image)
        }
        let first = try submit(frame, x: 0.25, scale: 0.5)
        try await ready(a); XCTAssertEqual(try a.drain(), ["PUBLISHED"]); try copy(first); try event("first-held")
        let scroll = FrameToken(sceneId: frame.sceneId, sceneRevision: frame.sceneRevision, viewportVersion: 2,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 2)
        try a.expect(scroll, layer: stroke.layerId); try event("scroll-old-retired")
        XCTAssertFalse(try images[0].draw(try bitmap(), in: .zero))
        _ = try submit(scroll, x: 4.25, scale: 0.5, blocked: true)
        let untilRunning = Date().addingTimeInterval(8)
        while try a.executor.status().entries.first?.stage != .running && Date() < untilRunning {
            try await Task.sleep(nanoseconds: 1_000_000)
        }
        XCTAssertEqual(try a.executor.status().entries.first?.stage, .running)
        let cancelled = try submit(scroll, x: 4.25, scale: 0.5)
        XCTAssertEqual(try a.executor.status().entries.last?.stage, .queued)
        XCTAssertNil(try a.submit(stroke: stroke, frame: scroll, originX: 4.25))
        try event("two-jobs-rejected-third"); try a.cancel(cancelled); try event("queued-cancelled")
        gate.signal()
        let untilReady = Date().addingTimeInterval(8)
        while try a.executor.status().entries.contains(where: { $0.stage != .ready }) && Date() < untilReady {
            try await Task.sleep(nanoseconds: 1_000_000)
        }
        XCTAssertTrue(try a.executor.status().entries.allSatisfy { $0.stage == .ready }); try event("ready-before-ack")
        let zoom = FrameToken(sceneId: frame.sceneId, sceneRevision: frame.sceneRevision, viewportVersion: 3,
            sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 3)
        try a.expect(zoom, layer: stroke.layerId); XCTAssertEqual(try a.drain(), ["DISCARDED", "FAILED"])
        try event("late-and-cancelled-ack")
        let last = try submit(zoom, x: 4.25, scale: 0.25)
        try await ready(a); XCTAssertEqual(try a.drain(), ["PUBLISHED"]); try copy(last); try event("zoom-image-held")
        try await stop(a); try event("closed-two-readers"); XCTAssertFalse(a.isDrained)
        XCTAssertTrue(try images[1].close()); try event("new-reader-released")
        XCTAssertTrue(try images[0].close()); try event("old-reader-released"); XCTAssertTrue(a.isDrained)
        // All worker closures finished; read the diagnostic under the same lock.
        let workerStarts: [UInt64] = { lock.lock(); defer { lock.unlock() }; return starts }()
        XCTAssertEqual(workerStarts.count, 4)
        let queueWaits = zip(workerStarts, admissions).map { start, call -> [String: UInt64] in
            ["submit_elapsed_ns": call.1 - call.0, "request_to_worker_ns": start - call.0,
             "queue_handoff_wait_lower_ns": start > call.1 ? start - call.1 : 0,
             "queue_handoff_wait_upper_ns": start - call.0]
        }
        let trace: [String: Any] = ["trace_id": "dev034-fixed-viewport-v1", "events": events,
            "queue_wait_ns": queueWaits, "copies": copies, "total_budget": 210000, "resident_budget": 32768,
            "max_jobs": 2, "input_points": 4, "viewports": [[0.25, 8, 0.5], [4.25, 8, 0.5], [4.25, 8, 0.25]],
            "timing_scope": "One iOS Simulator run; Admission-to-beforeCompute wait bounded by submit call timestamps; includes controlled worker gate and handoff overhead; copy is create API elapsed, not heap/GPU",
            "closed_drained": a.isDrained]
        let attachment = XCTAttachment(data: try JSONSerialization.data(withJSONObject: trace, options: [.sortedKeys]),
            uniformTypeIdentifier: "public.json")
        attachment.name = "notecore-apple-render-trace.json"; attachment.lifetime = .keepAlways; add(attachment)
    }

}

// Isolated fixed-grid composition. These stamps describe the actual inputs used by this backend.
private enum MixedTileDependency: Equatable {
    struct Glyph: Equatable {
        let font: String
        let id: CGGlyph
        let position: CGPoint
    }
    case missing(source: String)
    case image(source: String, width: Int, height: Int, mirrored: Bool)
    case text([Glyph])
}

private struct MixedTilePlan {
    let slot: NSString
    let dependency: MixedTileDependency
    let draw: (CGContext) -> Void
}

private final class MixedTileReleaseReceipt {
    private let lock = NSLock()
    private var freed = false
    var confirmed: Bool { lock.withLock { freed } }
    func release(_ data: UnsafeRawPointer) {
        UnsafeMutableRawPointer(mutating: data).deallocate()
        lock.withLock { precondition(!freed); freed = true }
    }
}

private final class MixedNativeTile: NSObject {
    static let width = 96, height = 120, stride = width * 4
    static let bytes = Int64(stride * height)
    static let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
    static let layout = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
    let dependency: MixedTileDependency
    let receipt = MixedTileReleaseReceipt()
    var image: CGImage?

    init(plan: MixedTilePlan) throws {
        dependency = plan.dependency
        let bytes = Int(Self.bytes)
        let data = UnsafeMutableRawPointer.allocate(byteCount: bytes, alignment: 16)
        guard let context = CGContext(data: data, width: Self.width, height: Self.height,
            bitsPerComponent: 8, bytesPerRow: Self.stride, space: Self.colorSpace, bitmapInfo: Self.layout) else {
            data.deallocate()
            throw CocoaError(.coderInvalidValue)
        }
        let rect = CGRect(x: 0, y: 0, width: Self.width, height: Self.height)
        context.setFillColor(CGColor(gray: 1, alpha: 1))
        context.fill(rect)
        plan.draw(context)
        let info = Unmanaged.passRetained(receipt).toOpaque()
        guard let provider = CGDataProvider(dataInfo: info, data: data, size: bytes, releaseData: { info, data, _ in
            Unmanaged<MixedTileReleaseReceipt>.fromOpaque(info!).takeRetainedValue().release(data)
        }) else {
            Unmanaged<MixedTileReleaseReceipt>.fromOpaque(info).release()
            data.deallocate()
            throw CocoaError(.coderInvalidValue)
        }
        image = try XCTUnwrap(CGImage(width: Self.width, height: Self.height, bitsPerComponent: 8,
            bitsPerPixel: 32, bytesPerRow: Self.stride, space: Self.colorSpace,
            bitmapInfo: CGBitmapInfo(rawValue: Self.layout), provider: provider, decode: nil,
            shouldInterpolate: false, intent: .defaultIntent))
    }

    func pixels() throws -> Data {
        try autoreleasepool {
            let data = try XCTUnwrap(image?.dataProvider?.data) as Data
            XCTAssertEqual(Int64(data.count), Self.bytes)
            // The comparison bytes must not keep a Core Graphics provider alive.
            return data.withUnsafeBytes { Data($0) }
        }
    }
}

extension BrushRenderHostTests {
    @MainActor func testControlledPressureInputMatchesActiveFallbackAndProvider() async throws {
        let layer = LayerId(value: "ink")
        let text = try MixedPreviewObjects.shared.singleStyleText(id: ObjectId(value: "text"), layer: layer,
            revision: 1, transform: Affine2D(a: 1, b: 0, c: 0, d: 1, tx: 0, ty: 0),
            text: "Mixed", width: 16, height: 16, points: 12, argb: -1, bold: false)
        let scene = SceneSnapshot.companion.restoredObjects(id: SceneId(value: "pressure-presentation"), revision: 1, objects: [text])
        let root = DocumentRoot.companion.compose(title: "Pressure", scene: scene, pages: [
            PageDescriptor(id: PageId(value: "page"), layerId: layer, width: 200, height: 200, paper: .blank, contentRevision: 1)
        ])
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-pressure-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let model = PreviewModel(directory: directory, observeWriteBoundary: { _ in XCTFail("Controlled session wrote a file") })
        let raster = AppleMixedInkRaster(retainedBytes: 0, objectBytes: { _ in KotlinLong(value: 512) },
            draw: { _, _, _, _, _, _, _, _, _ in KotlinLong(value: 1) })
        let note = try model.adoptMixedMemory(root, ink: AppleMixedMemoryInk(raster: raster, contains: { _ in true }, drawFallback: { _, _ in }))
        let view = InkUIView(note: note)
        view.renderModel = model; view.contentScaleFactor = 1
        view.frame = CGRect(x: 0, y: 0, width: 200, height: 200); view.layoutIfNeeded()
        view.penKind = .pressure; view.penWidth = 16; view.penColor = Int32(bitPattern: 0x80000000)
        view.failed = { XCTFail($0) }
        _ = viewImage(view)
        try await eventually { model.inkFramePublications == 1 }
        XCTAssertTrue(view.beginInkForTesting(at: CGPoint(x: 30, y: 100), time: 1, pressure: 0))
        for sample in 1...128 {
            view.moveInkForTesting(to: CGPoint(x: 30 + Double(sample) * 35 / 128, y: 100),
                time: Int64(sample + 1), pressure: 0)
        }
        _ = viewImage(view)
        XCTAssertEqual(view.pressurePathConversions.sealed, 1)
        XCTAssertEqual(view.pressurePathConversions.tail, 0)
        view.moveInkForTesting(to: CGPoint(x: 80, y: 100), time: 130, pressure: 1)
        _ = viewImage(view)
        XCTAssertEqual(view.pressurePathConversions.sealed, 1)
        XCTAssertEqual(view.pressurePathConversions.tail, 1)
        view.moveInkForTesting(to: CGPoint(x: 150, y: 100), time: 131, pressure: 1)
        func assertPressurePixels(_ image: CGImage) throws {
            for (x, y) in [(50, 100), (65, 100), (130, 105)] {
                let channels = try pixel(image, x, y)
                XCTAssertTrue(channels.prefix(3).allSatisfy { (125...130).contains($0) }, "\(x),\(y): \(channels)")
                XCTAssertEqual(channels[3], 255)
            }
            XCTAssertEqual(try pixel(image, 50, 105), [255, 255, 255, 255])
        }
        try assertPressurePixels(viewImage(view))
        XCTAssertEqual(view.pressurePathConversions.sealed, 1)
        XCTAssertEqual(view.pressurePathConversions.tail, 2)
        try assertPressurePixels(viewImage(view))
        XCTAssertEqual(view.pressurePathConversions.sealed, 1)
        XCTAssertEqual(view.pressurePathConversions.tail, 2)
        XCTAssertTrue(note.snapshot() === root)
        view.endInkForTesting(at: CGPoint(x: 170, y: 100), time: 132, pressure: 1)
        XCTAssertEqual(view.pressurePathConversions.sealed, 0)
        XCTAssertEqual(view.pressurePathConversions.tail, 0)
        XCTAssertEqual(note.changeVersion, 2)
        let stroke = note.stroke(index: 0)
        XCTAssertEqual(stroke.brush.kind, .pressure)
        XCTAssertEqual((0..<stroke.samples.size).map { stroke.samples.pressure(index: $0) },
            Array(repeating: Float(0), count: 129) + Array(repeating: Float(1), count: 3))
        view.renderModel = nil // Draw only the same committed ink through the fallback.
        try assertPressurePixels(viewImage(view))
        view.renderModel = model
        _ = viewImage(view)
        try await eventually { model.inkFramePublications == 2 }
        let draws = model.inkFrameDraws
        try assertPressurePixels(viewImage(view))
        XCTAssertGreaterThan(model.inkFrameDraws, draws)
        XCTAssertTrue(model.finishMixedMemory(note)?.scene.findObject(id: text.id) === text)
        try await eventually { !model.inkOwnerRetained && model.inkChargedBytes == 0 }
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually { model.ownerRetirementStatus.workerStopped }
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), [])
        print("NOTECORE_PRESSURE_PRESENTATION revision=2 samples=132 publications=2 files=0 seam=single_alpha native_sealed=1 native_tail=2")
    }

    @MainActor func testControlledMixedPressureToolsThroughOriginalPreviewModel() async throws {
        let layer = LayerId(value: "ink")
        let identity = Affine2D(a: 1, b: 0, c: 0, d: 1, tx: 0, ty: 0)
        func pressure(_ id: String, _ x: Double) -> StrokeObject {
            let xs = KotlinDoubleArray(size: 1), ys = KotlinDoubleArray(size: 1)
            xs.set(index: 0, value: x); ys.set(index: 0, value: 100)
            let samples = StrokeSamples.companion.doCopyOf(xs: xs, ys: ys,
                pressures: KotlinFloatArray(size: 1), timesMicros: KotlinLongArray(size: 1))
            return StrokeObject(id: ObjectId(value: id), objectRevision: 1, layerId: layer,
                brush: BrushSpec(kind: .pressure, algorithmVersion: 1, width: 8, argb: -1),
                samples: samples, transform: identity)
        }
        let first = pressure("z-first", 40), second = pressure("a-second", 80)
        let text = try MixedPreviewObjects.shared.singleStyleText(id: ObjectId(value: "text"), layer: layer,
            revision: 1, transform: identity, text: "Mixed", width: 90, height: 120, points: 12, argb: -1, bold: false)
        let scene = SceneSnapshot.companion.restoredObjects(id: SceneId(value: "pressure-tools"), revision: 1,
            objects: [first, text, second])
        let root = DocumentRoot.companion.compose(title: "Mixed", scene: scene, pages: [
            PageDescriptor(id: PageId(value: "page"), layerId: layer, width: 595, height: 842, paper: .blank, contentRevision: 1)
        ])
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-pressure-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: directory) }
        let model = PreviewModel(directory: directory, observeWriteBoundary: { _ in XCTFail("Controlled tool session attempted a write") })
        let raster = AppleMixedInkRaster(retainedBytes: 0, objectBytes: { object in KotlinLong(value: object.id == text.id ? 512 : 0) },
            draw: { _, _, _, _, _, _, _, _, _ in XCTFail("No canvas was attached"); return KotlinLong(value: -1) })
        let note = try model.adoptMixedMemory(root, ink: AppleMixedMemoryInk(raster: raster,
            contains: { $0.id == text.id }, drawFallback: { _, _ in XCTFail("No canvas was attached") }))
        func box(_ top: Double, _ bottom: Double) -> [PointD] {
            [PointD(x: 35, y: top), PointD(x: 85, y: top), PointD(x: 85, y: bottom), PointD(x: 35, y: bottom)]
        }
        XCTAssertTrue(note.eraseStrokes(path: [PointD(x: 40, y: 103.5)], radius: 0.5))
        XCTAssertTrue(note.snapshot() === root)
        XCTAssertTrue(note.lassoSelect(polygon: box(103, 104)))
        XCTAssertTrue(note.selectedStrokeIds.isEmpty)
        XCTAssertTrue(note.lassoSelect(polygon: box(99, 101)))
        XCTAssertEqual(note.selectedStrokeIds.map(\.value), ["z-first", "a-second"])
        XCTAssertTrue(note.transformSelection(dx: 0, dy: 10, scaleFactor: 1, anchor: PointD(x: 0, y: 0)))
        XCTAssertEqual(note.changeVersion, 2)
        XCTAssertTrue(note.lassoSelect(polygon: box(99, 101)))
        XCTAssertTrue(note.selectedStrokeIds.isEmpty)
        XCTAssertTrue(note.undo())
        XCTAssertEqual(note.changeVersion, 3)
        XCTAssertTrue(note.eraseStrokes(path: [PointD(x: 35, y: 100), PointD(x: 85, y: 100)], radius: 0.5))
        XCTAssertEqual(note.changeVersion, 4)
        XCTAssertEqual(note.snapshot().scene.sceneObjects().map { $0.id.value }, ["text"])
        XCTAssertTrue(note.undo())
        XCTAssertEqual(note.changeVersion, 5)
        XCTAssertFalse(note.canUndo)
        XCTAssertEqual(note.snapshot().scene.sceneObjects().map { $0.id.value }, ["z-first", "text", "a-second"])
        XCTAssertTrue(note.redo())
        let final = try XCTUnwrap(model.finishMixedMemory(note))
        XCTAssertEqual(final.revision, 6)
        XCTAssertEqual(final.scene.sceneObjects().map { $0.id.value }, ["text"])
        XCTAssertTrue(final.scene.findObject(id: text.id) === text)
        XCTAssertEqual(model.beginOwnerRetirement(), .started)
        try await eventually { model.ownerRetirementStatus.workerStopped }
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), [])
        print("NOTECORE_MIXED_PRESSURE_TOOLS revision=6 ordered_hits=2 files=0")
    }

    @MainActor func testNativeMixedTileDependenciesAndProviderRetirement() async throws {
        let rect = CGRect(x: 0, y: 0, width: MixedNativeTile.width, height: MixedNativeTile.height)
        let slotImage: NSString = "image", slotText: NSString = "text"
        let source = try XCTUnwrap(CGContext(data: nil, width: 80, height: 120, bitsPerComponent: 8,
            bytesPerRow: 320, space: MixedNativeTile.colorSpace, bitmapInfo: MixedNativeTile.layout))
        source.setFillColor(red: 0.8, green: 0.2, blue: 0, alpha: 1)
        source.fill(CGRect(x: 0, y: 0, width: 80, height: 120))
        source.setFillColor(red: 0, green: 0.2, blue: 0.8, alpha: 1)
        source.fill(CGRect(x: 0, y: 0, width: 25, height: 120))
        let encoded = NSMutableData()
        let encoder = try XCTUnwrap(CGImageDestinationCreateWithData(encoded, "public.png" as CFString, 1, nil))
        CGImageDestinationAddImage(encoder, try XCTUnwrap(source.makeImage()), nil)
        XCTAssertTrue(CGImageDestinationFinalize(encoder))
        let sourceHash = SHA256.hash(data: encoded as Data).map { String(format: "%02x", $0) }.joined()
        let reader = try XCTUnwrap(CGImageSourceCreateWithData(encoded, nil))
        let full = try XCTUnwrap(CGImageSourceCreateImageAtIndex(reader, 0,
            [kCGImageSourceShouldCacheImmediately as String: true] as CFDictionary))
        let thumbnail = try XCTUnwrap(CGImageSourceCreateThumbnailAtIndex(reader, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways as String: true,
            kCGImageSourceShouldCacheImmediately as String: true,
            kCGImageSourceThumbnailMaxPixelSize as String: 60,
        ] as CFDictionary))
        XCTAssertEqual(full.width, thumbnail.width * 2)
        XCTAssertEqual(full.height, thumbnail.height * 2)

        let missing = MixedTilePlan(slot: slotImage, dependency: .missing(source: sourceHash)) { context in
            context.setFillColor(CGColor(gray: 0.6, alpha: 1))
            context.fill(rect)
        }
        func imagePlan(_ image: CGImage, mirrored: Bool) -> MixedTilePlan {
            MixedTilePlan(slot: slotImage, dependency: .image(source: sourceHash,
                width: image.width, height: image.height, mirrored: mirrored)) { context in
                context.interpolationQuality = .none
                if mirrored { context.translateBy(x: rect.width, y: 0); context.scaleBy(x: -1, y: 1) }
                context.draw(image, in: rect)
            }
        }
        let high = imagePlan(full, mirrored: false), low = imagePlan(thumbnail, mirrored: true)
        let primary = CTFontCreateWithName("Helvetica" as CFString, 26, nil)
        let logicalText = "骨直令"
        let characters = Array(logicalText.utf16)
        var primaryGlyphs = Array(repeating: CGGlyph(0), count: characters.count)
        XCTAssertFalse(CTFontGetGlyphsForCharacters(primary, characters, &primaryGlyphs, characters.count))
        func textPlan(_ actualName: String) throws -> MixedTilePlan {
            let fallback = CTFontDescriptorCreateWithNameAndSize(actualName as CFString, 26)
            let cascade = CTFontDescriptorCreateWithAttributes([
                kCTFontCascadeListAttribute as String: [fallback],
            ] as CFDictionary)
            let font = CTFontCreateCopyWithAttributes(primary, 26, nil, cascade)
            XCTAssertEqual(CTFontCopyPostScriptName(font) as String, CTFontCopyPostScriptName(primary) as String)
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: logicalText, attributes: [
                NSAttributedString.Key(kCTFontAttributeName as String): font,
            ]))
            let runs = CTLineGetGlyphRuns(line) as! [CTRun]
            var stamp = [MixedTileDependency.Glyph]()
            for run in runs {
                let attributes = CTRunGetAttributes(run) as NSDictionary
                let resolved = attributes[kCTFontAttributeName] as! CTFont
                let name = CTFontCopyPostScriptName(resolved) as String
                XCTAssertEqual(name, actualName)
                let count = CTRunGetGlyphCount(run)
                var glyphs = Array(repeating: CGGlyph(0), count: count)
                var positions = Array(repeating: CGPoint.zero, count: count)
                CTRunGetGlyphs(run, CFRange(location: 0, length: 0), &glyphs)
                CTRunGetPositions(run, CFRange(location: 0, length: 0), &positions)
                stamp += zip(glyphs, positions).map { .init(font: name, id: $0, position: $1) }
            }
            XCTAssertEqual(stamp.count, characters.count)
            XCTAssertTrue(stamp.allSatisfy { $0.id != 0 })
            return MixedTilePlan(slot: slotText, dependency: .text(stamp)) { context in
                context.textPosition = CGPoint(x: 5, y: 52)
                CTLineDraw(line, context)
            }
        }
        let firstFont = "HiraginoSans-W3", secondFont = "PingFangSC-Regular"
        let firstText = try textPlan(firstFont), secondText = try textPlan(secondFont)

        let size = MixedNativeTile.bytes
        let pool = ResourceLeasePool<NSString, MixedNativeTile>(residentBudget: 2 * size, totalBudget: 4 * size,
            maxResources: 8, maxLeases: 2, releaseLane: .owner)
        let scene = SceneId(value: "native-mixed-tile")
        func frame(_ request: Int64) -> FrameToken {
            FrameToken(sceneId: scene, sceneRevision: 1, viewportVersion: 1,
                sessionGeneration: 1, surfaceGeneration: 1, requestSequence: request)
        }
        let gate = FramePublicationGate(initial: frame(1))
        var peak: Int64 = 0
        var released = 0
        var hitsByRequest = [[String]]()
        typealias Ticket = ResourceReleaseTicket<MixedNativeTile>
        func reserve() throws -> ResourceReservation {
            let token = try XCTUnwrap((pool.reserve(bytes: size) as? ReservationResultReserved)?.reservation)
            peak = max(peak, pool.chargedBytes)
            if pool.chargedBytes == pool.totalBudget {
                let refused = try XCTUnwrap(pool.reserve(bytes: 1) as? ReservationResultRejected)
                XCTAssertEqual(refused.reason, .totalLimit)
            }
            return token
        }
        func settle(_ ticket: Ticket) {
            guard ticket.value.receipt.confirmed else { return XCTFail("Provider bytes are still retained") }
            XCTAssertEqual(pool.completeRelease(ticket: ticket, outcome: .released), .updated)
            released += 1
        }
        func releaseReady() async throws {
            while let item = pool.nextRelease(destination: .owner) as? ResourceReleaseDispatchReady<MixedNativeTile> {
                autoreleasepool { item.ticket.value.image = nil }
                try await eventually { item.ticket.value.receipt.confirmed }
                settle(item.ticket)
            }
        }
        func step(_ sequence: Int64, _ image: MixedTilePlan, _ text: MixedTilePlan, hits expected: [String]) async throws {
            let request = frame(sequence)
            XCTAssertTrue(gate.expect(token: request))
            var hits = [String]()
            for plan in [image, text] {
                let reader = (pool.borrow(key: plan.slot) as? ResourceBorrowBorrowed<MixedNativeTile>)?.lease
                let cold = try autoreleasepool { try MixedNativeTile(plan: plan).pixels() }
                if let reader, reader.value.dependency == plan.dependency {
                    hits.append(plan.slot as String)
                    XCTAssertEqual(try reader.value.pixels(), cold)
                } else {
                    if let reader { XCTAssertNotEqual(try reader.value.pixels(), cold, "request \(sequence) \(plan.slot)") }
                    let charge = try reserve()
                    let fresh = try autoreleasepool { try MixedNativeTile(plan: plan) }
                    XCTAssertEqual(try fresh.pixels(), cold)
                    XCTAssertTrue(gate.canPublish(token: request))
                    XCTAssertTrue(pool.publish(reservation: charge, key: plan.slot, value: fresh) is ResourcePublicationResident)
                    if let reader {
                        XCTAssertFalse(reader.value.receipt.confirmed)
                        XCTAssertEqual(pool.retiredBytes, size)
                        XCTAssertTrue(pool.nextRelease(destination: .owner) is ResourceReleaseDispatchIdle)
                    }
                }
                if let reader { XCTAssertEqual(pool.returnLease(lease: reader), .returned) }
                try await releaseReady()
            }
            XCTAssertEqual(hits, expected)
            hitsByRequest.append(hits)
        }
        try await step(1, missing, firstText, hits: [])
        try await step(2, missing, firstText, hits: ["image", "text"])
        try await step(3, high, firstText, hits: ["text"])

        let worker = try AppleBoundedOwnerExecutor(maxEntries: 1, maxBytes: size, automaticPump: false)
        defer { try? worker.stopAccepting() }
        let obsolete = try reserve()
        var resultRetired = false
        let admission = try worker.submit(input: frame(3), chargedBytes: size, compute: { _ in
            precondition(!Thread.isMainThread)
            return try MixedNativeTile(plan: high)
        }, receive: { request, result in
            XCTAssertTrue(Thread.isMainThread)
            if case .succeeded(let tile) = result {
                XCTAssertFalse(gate.canPublish(token: request))
                resultRetired = pool.publishRetired(reservation: obsolete, value: tile) is ResourcePublicationRetired
            }
            return .acknowledged
        })
        guard case .accepted = admission else { return XCTFail("worker admission") }
        try worker.stopAccepting()
        try await eventually { (try? worker.status().workerStopped) == true }
        XCTAssertEqual(try worker.status().entries.map { $0.stage }, [.ready])
        XCTAssertEqual(try worker.status().chargedBytes, size)
        try await step(4, low, firstText, hits: ["text"])
        XCTAssertEqual(try worker.drainResults().acknowledged, 1)
        XCTAssertTrue(resultRetired)
        XCTAssertTrue(try worker.status().isDrained)
        XCTAssertEqual(pool.retiredBytes, size)
        try await releaseReady()

        try await step(5, low, secondText, hits: ["image"])
        try await step(6, low, secondText, hits: ["image", "text"])

        let lease = try XCTUnwrap((pool.borrow(key: slotImage) as? ResourceBorrowBorrowed<MixedNativeTile>)?.lease)
        nonisolated(unsafe) var heldProvider = lease.value.image?.dataProvider
        XCTAssertNotNil(heldProvider)
        XCTAssertEqual(pool.returnLease(lease: lease), .returned)
        XCTAssertTrue(pool.evict(key: slotImage))
        let pending = try XCTUnwrap((pool.nextRelease(destination: .owner) as? ResourceReleaseDispatchReady<MixedNativeTile>)?.ticket)
        pending.value.image = nil
        gate.close()
        pool.close()
        try await releaseReady()
        XCTAssertFalse(pending.value.receipt.confirmed)
        XCTAssertFalse(pool.isDrained)
        XCTAssertEqual(pool.chargedBytes, size)
        await withCheckedContinuation { continuation in
            DispatchQueue.global().async { heldProvider = nil; continuation.resume() }
        }
        try await eventually { pending.value.receipt.confirmed }
        settle(pending)
        XCTAssertTrue(pool.isDrained)
        XCTAssertEqual(peak, 4 * size)
        XCTAssertEqual(released, 6)
        let evidence: [String: Any] = [
            "trace_id": "c1-apple-mixed-tile-v1", "source_sha256": sourceHash,
            "decoded_dimensions": [full.width, full.height, thumbnail.width, thumbnail.height],
            "font_faces": [firstFont, secondFont], "hits": hitsByRequest, "cold_tile_comparisons": 12,
            "scene_revision": 1, "tile_bytes": size, "peak_charged_tile_bytes": peak,
            "released_tiles": released, "late_worker_result_retired": resultRetired,
            "provider_held_bytes_after_close": size, "provider_confirmed_after_foreign_release": true,
        ]
        let artifact = XCTAttachment(data: try JSONSerialization.data(withJSONObject: evidence, options: [.sortedKeys]),
            uniformTypeIdentifier: "public.json")
        artifact.name = "c1-apple-mixed-tile.json"
        artifact.lifetime = .keepAlways
        add(artifact)
    }
}

private struct S2BodyReader {
    let body: Data
    var offset = 0

    mutating func integer<T: FixedWidthInteger>(_ type: T.Type) throws -> T {
        guard offset <= body.count - MemoryLayout<T>.size else { throw Failure.fixture }
        let bits = body.withUnsafeBytes { $0.loadUnaligned(fromByteOffset: offset, as: type) }
        offset += MemoryLayout<T>.size
        return T(bigEndian: bits)
    }

    mutating func text() throws -> String {
        let count = Int(try integer(UInt32.self))
        guard count <= 4096, offset <= body.count - count,
              let value = String(data: body[offset..<(offset + count)], encoding: .utf8) else { throw Failure.fixture }
        offset += count
        return value
    }

    mutating func double() throws -> Double { Double(bitPattern: try integer(UInt64.self)) }
    enum Failure: Error { case fixture }
}

private struct S2Artwork {
    let transform: Affine2D
    let size: CGSize
    let artwork: Content
    enum Content { case image(CGImage), text(CTLine, CGFloat) }

    func draw(_ context: CGContext) {
        let pose = transform
        context.concatenate(CGAffineTransform(a: pose.a, b: pose.b, c: pose.c, d: pose.d, tx: pose.tx, ty: pose.ty))
        let box = CGRect(origin: .zero, size: size)
        context.clip(to: box)
        switch artwork {
        case .image(let source):
            context.translateBy(x: 0, y: size.height); context.scaleBy(x: 1, y: -1)
            context.interpolationQuality = .medium
            context.draw(source, in: box)
        case .text(let line, let ascent):
            context.translateBy(x: 0, y: ascent); context.scaleBy(x: 1, y: -1)
            context.textMatrix = .identity
            context.textPosition = .zero
            CTLineDraw(line, context)
        }
    }
}

private final class S2ProviderView: UIView {
    var frameImage: AppleBrushImageExperiment?
    private(set) var drawCount = 0

    override func draw(_ rect: CGRect) {
        guard let context = UIGraphicsGetCurrentContext() else { return }
        context.setFillColor(UIColor.white.cgColor)
        context.fill(bounds)
        guard let frameImage else { return }
        context.saveGState()
        context.translateBy(x: 0, y: bounds.height); context.scaleBy(x: 1, y: -1)
        if (try? frameImage.drawUIKit(context, in: bounds)) == true { drawCount += 1 }
        context.restoreGState()
    }
}

extension BrushRenderHostTests {
    private func readMixedS2Fixture(bodyURL: URL? = nil, originalURLs: [String: URL]? = nil, pressureWidth: Double? = nil)
        throws -> (DocumentRoot, [String: S2Artwork], Int, Int64, String) {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let bundled = Bundle(for: BrushRenderHostTests.self).url(forResource: "m1-s2", withExtension: nil)
        let file = bodyURL ?? bundled?.appendingPathComponent("body")
            ?? root.appendingPathComponent("build/s2-checkpoint-input-20261202/s2-before.bin")
        let body = try Data(contentsOf: file, options: .mappedIfSafe)
        let hash = SHA256.hash(data: body).map { String(format: "%02x", $0) }.joined()
        guard hash == "2c13f54f3747e1f1e62a1691cc6214f3fb215fe2f6a6a4ef7709546cac3dd524",
              body.prefix(8) == Data("NCS2BIN1".utf8) else { throw S2BodyReader.Failure.fixture }

        var reader = S2BodyReader(body: body, offset: 8)
        let document = SceneId(value: try reader.text())
        let revision = try reader.integer(Int64.self)
        guard revision == 1, try reader.text() == "S2 with images and text",
              try reader.integer(UInt32.self) == 1, try reader.text() == "s2-page" else { throw S2BodyReader.Failure.fixture }
        let layerName = try reader.text()
        let layer = LayerId(value: layerName)
        guard layerName == "ink", try reader.double() == 595, try reader.double() == 2400,
              try reader.text() == "BLANK", try reader.integer(Int64.self) == revision,
              try reader.integer(UInt32.self) == 10100 else { throw S2BodyReader.Failure.fixture }
        var originals = originalURLs ?? [:]
        if originalURLs == nil, let bundled {
            let names = try FileManager.default.contentsOfDirectory(atPath: bundled.path)
            let assetNames = names.filter { $0 != "body" }
            guard assetNames.count == 16 && assetNames.allSatisfy({
                $0.range(of: "^[0-9a-f]{64}$", options: .regularExpression) != nil
            }) else { throw S2BodyReader.Failure.fixture }
            originals = Dictionary(uniqueKeysWithValues: assetNames.map { ($0, bundled.appendingPathComponent($0)) })
            print("NOTECORE_APPLE_S2_FIXTURE source=bundle")
        } else if originalURLs == nil {
            let assetRoot = root.appendingPathComponent("fixtures/image-orientation", isDirectory: true)
            let manifestData = try Data(contentsOf: assetRoot.appendingPathComponent("manifest.json"))
            let manifest = try XCTUnwrap(JSONSerialization.jsonObject(with: manifestData) as? [String: Any])
            let cases = try XCTUnwrap(manifest["cases"] as? [[String: Any]])
            for entry in cases {
                let digest = try XCTUnwrap(entry["sha256"] as? String)
                let path = try XCTUnwrap(entry["file"] as? String)
                originals[digest] = assetRoot.appendingPathComponent(path)
            }
        }

        var images = [String: CGImage]()
        var artwork = [String: S2Artwork]()
        var objects = [any SceneObject]()
        objects.reserveCapacity(10100)
        for _ in 0..<10100 {
            let kind = try reader.integer(UInt8.self)
            let id = ObjectId(value: try reader.text())
            guard try reader.text() == layerName else { throw S2BodyReader.Failure.fixture }
            let epoch = try reader.integer(Int64.self)
            let pose = try Affine2D(a: reader.double(), b: reader.double(), c: reader.double(), d: reader.double(),
                                    tx: reader.double(), ty: reader.double())
            switch kind {
            case 1:
                guard try reader.text() == "MONOLINE" else { throw S2BodyReader.Failure.fixture }
                let version = try reader.integer(Int32.self)
                let seedWidth = try reader.double()
                let brush = try BrushSpec(kind: pressureWidth == nil ? .monoline : .pressure, algorithmVersion: version,
                                          width: pressureWidth ?? seedWidth, argb: reader.integer(Int32.self))
                guard try reader.integer(UInt32.self) == 100 else { throw S2BodyReader.Failure.fixture }
                let x = KotlinDoubleArray(size: 100), y = KotlinDoubleArray(size: 100)
                let p = KotlinFloatArray(size: 100), t = KotlinLongArray(size: 100)
                for n: Int32 in 0..<100 {
                    x.set(index: n, value: try reader.double()); y.set(index: n, value: try reader.double())
                    p.set(index: n, value: Float(bitPattern: try reader.integer(UInt32.self)))
                    t.set(index: n, value: try reader.integer(Int64.self))
                }
                let samples = StrokeSamples.companion.doCopyOf(xs: x, ys: y, pressures: p, timesMicros: t)
                objects.append(StrokeObject(id: id, objectRevision: epoch, layerId: layer, brush: brush,
                                            samples: samples, transform: pose))
            case 2:
                let key = try reader.text(), length = try reader.integer(Int64.self), format = try reader.text()
                let width = try reader.integer(Int32.self), height = try reader.integer(Int32.self)
                let orientation = try reader.integer(Int32.self)
                guard ["JPEG", "PNG"].contains(format), (1...8).contains(orientation) else { throw S2BodyReader.Failure.fixture }
                let image: CGImage
                if let cached = images[key] { image = cached }
                else {
                    let payload = try Data(contentsOf: XCTUnwrap(originals[key]))
                    guard payload.count == length,
                          SHA256.hash(data: payload).map({ String(format: "%02x", $0) }).joined() == key,
                          let source = CGImageSourceCreateWithData(payload as CFData, nil),
                          let decoded = CGImageSourceCreateImageAtIndex(source, 0,
                              [kCGImageSourceShouldCacheImmediately: true] as CFDictionary) else { throw S2BodyReader.Failure.fixture }
                    image = decoded
                    images[key] = image
                }
                guard image.width == Int(width), image.height == Int(height) else { throw S2BodyReader.Failure.fixture }
                objects.append(try MixedPreviewObjects.shared.image(id: id, layer: layer, revision: epoch, transform: pose,
                    sha256: key, encodedBytes: length, format: format, width: width, height: height, orientation: orientation))
                artwork[id.value] = S2Artwork(transform: pose, size: CGSize(width: Int(width), height: Int(height)), artwork: .image(image))
            case 3:
                let value = try reader.text(), width = try reader.double(), height = try reader.double()
                let points = try reader.double(), argb = try reader.integer(UInt32.self)
                let bold = try reader.integer(UInt8.self)
                guard try reader.integer(UInt8.self) == 0, try reader.integer(UInt32.self) == 1,
                      try reader.integer(UInt32.self) == 0, try reader.integer(UInt32.self) == UInt32(value.utf16.count),
                      try reader.double() == points, try reader.integer(UInt32.self) == argb,
                      try reader.integer(UInt8.self) == bold, try reader.integer(UInt8.self) == 0 else { throw S2BodyReader.Failure.fixture }
                let font = bold == 0 ? UIFont.systemFont(ofSize: points) : UIFont.boldSystemFont(ofSize: points)
                let color = UIColor(red: CGFloat((argb >> 16) & 255) / 255, green: CGFloat((argb >> 8) & 255) / 255,
                                    blue: CGFloat(argb & 255) / 255, alpha: CGFloat(argb >> 24) / 255)
                let line = CTLineCreateWithAttributedString(NSAttributedString(string: value,
                    attributes: [.font: font, .foregroundColor: color]))
                objects.append(try MixedPreviewObjects.shared.singleStyleText(id: id, layer: layer, revision: epoch,
                    transform: pose, text: value, width: width, height: height, points: points, argb: Int32(bitPattern: argb), bold: bold != 0))
                artwork[id.value] = S2Artwork(transform: pose, size: CGSize(width: width, height: height), artwork: .text(line, font.ascender))
            default: throw S2BodyReader.Failure.fixture
            }
        }
        guard reader.offset == body.count, images.count == 16,
              artwork.count == 100 else { throw S2BodyReader.Failure.fixture }
        let bytes = images.values.reduce(Int64(0)) { $0 + Int64($1.bytesPerRow * $1.height) }
        if pressureWidth == 16 {
            let viewport = PreviewViewport()
            viewport.configurePage(width: 595, height: 2400)
            viewport.resize(width: 1024, height: 768)
            let x = KotlinDoubleArray(size: 2), y = KotlinDoubleArray(size: 2)
            let times = KotlinLongArray(size: 2)
            for index: Int32 in 0..<2 {
                let point = viewport.toScene(x: 480 + 64 * Double(index), y: 354.25)
                x.set(index: index, value: point.x); y.set(index: index, value: point.y)
                times.set(index: index, value: Int64(index))
            }
            let samples = StrokeSamples.companion.doCopyOf(xs: x, ys: y, pressures: KotlinFloatArray(size: 2), timesMicros: times)
            objects.append(StrokeObject(id: ObjectId(value: "s2-thin-pressure"), objectRevision: 1, layerId: layer,
                brush: BrushSpec(kind: .pressure, algorithmVersion: 1, width: 1.5, argb: Int32(bitPattern: 0xffff00ff)),
                samples: samples, transform: Affine2D(a: 1, b: 0, c: 0, d: 1, tx: 0, ty: 0)))
            let ax = KotlinDoubleArray(size: 3), ay = KotlinDoubleArray(size: 3)
            let pressures = KotlinFloatArray(size: 3), affineTimes = KotlinLongArray(size: 3)
            for index: Int32 in 0..<3 {
                ax.set(index: index, value: Double(index) * 32 / viewport.scale)
                affineTimes.set(index: index, value: Int64(index))
            }
            pressures.set(index: 1, value: 0.125)
            let anchor = viewport.toScene(x: 544, y: 422.125)
            objects.append(StrokeObject(id: ObjectId(value: "s2-affine-pressure"), objectRevision: 1, layerId: layer,
                brush: BrushSpec(kind: .pressure, algorithmVersion: 1, width: 8, argb: Int32(bitPattern: 0xffff00ff)),
                samples: StrokeSamples.companion.doCopyOf(xs: ax, ys: ay, pressures: pressures, timesMicros: affineTimes),
                transform: Affine2D(a: -1, b: -0.5, c: 0.25, d: 0.3125, tx: anchor.x, ty: anchor.y)))
        }
        let scene = SceneSnapshot.companion.restoredObjects(id: document, revision: revision, objects: objects)
        let page = PageDescriptor(id: PageId(value: "s2-page"), layerId: layer, width: 595, height: 2400,
                                  paper: .blank, contentRevision: revision)
        return (DocumentRoot.companion.compose(title: "S2 with images and text", scene: scene, pages: [page]),
                artwork, images.count, bytes, hash)
    }

    private func makeMixedInk(_ artwork: [String: S2Artwork], imageBytes: Int64,
                              didDraw: @escaping (String) -> Void = { _ in }) -> AppleMixedMemoryInk {
        let mixed = AppleMixedInkRaster(retainedBytes: imageBytes, objectBytes: { obj in
            KotlinLong(value: artwork[obj.id.value] != nil ? 512 : 0)
        }, draw: { obj, address, width, height, originX, originY, pixelSize, _, limit in
            autoreleasepool {
                let w = Int(width.intValue), h = Int(height.intValue)
                let work = Int64(w * h * 12)
                guard let art = artwork[obj.id.value], work <= limit.int64Value,
                      let pixels = UnsafeMutableRawPointer(bitPattern: Int(address.int64Value)),
                      let context = CGContext(data: pixels, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                          space: CGColorSpaceCreateDeviceRGB(),
                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue)
                else { return KotlinLong(value: -1) }
                context.translateBy(x: 0, y: Double(h)); context.scaleBy(x: 1, y: -1)
                context.scaleBy(x: 1 / pixelSize.doubleValue, y: 1 / pixelSize.doubleValue)
                context.translateBy(x: -originX.doubleValue, y: -originY.doubleValue)
                art.draw(context)
                context.flush()
                didDraw(obj.id.value)
                return KotlinLong(value: work)
            }
        })
        return AppleMixedMemoryInk(raster: mixed, contains: { artwork[$0.id.value] != nil },
                                   drawFallback: { object, context in artwork[object.id.value]?.draw(context) })
    }

    @MainActor func testMixedS2ThroughOriginalProviderAndUIKitWindow() async throws {
        let (root, artwork, imageCount, imageBytes, sha) = try readMixedS2Fixture()
        let scene = root.scene, layer = root.page(index: 0).layerId
        let token = FrameToken(sceneId: scene.id, sceneRevision: scene.revision, viewportVersion: 1,
                               sessionGeneration: 1, surfaceGeneration: 1, requestSequence: 1)
        let renderer = try AppleBrushRenderExperiment(frame: token, layer: layer, totalBytes: 64 * 1024 * 1024,
                                                       maxJobs: 2, residentBytes: 48 * 1024 * 1024)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive })
        let previousWindow = windowScene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: windowScene)
        let controller = UIViewController()
        let view = S2ProviderView(frame: CGRect(x: 0, y: 0, width: 512, height: 384))
        view.isOpaque = true
        window.rootViewController = controller
        controller.view.addSubview(view)
        window.makeKeyAndVisible()
        view.layoutIfNeeded()
        defer { window.isHidden = true; previousWindow?.makeKey(); try? renderer.close() }

        var drawn = Set<String>() // Written by the worker, observed after terminal ACK.
        let mixed = makeMixedInk(artwork, imageBytes: imageBytes) { drawn.insert($0) }.raster
        let viewport = PreviewViewport()
        viewport.configurePage(width: 595, height: 2400)
        viewport.resize(width: 1024, height: 768)
        let start = viewport.toScene(x: 0, y: 0)
        let dispatch = try XCTUnwrap(renderer.submitPage(scene: scene, frame: token, layer: layer,
            originX: start.x, originY: start.y, width: 1024, height: 768, pixelSize: 1 / viewport.scale,
            nativeAllowance: 1024 * 768 * 8, workingBytes: 2 * 1024 * 1024, maxEdgeTests: 100_000_000,
            staged: true, mixed: mixed))
        var ack: String?
        try await eventually(timeout: 100) {
            ack = try! renderer.drain().first ?? ack
            return ack != nil
        }
        XCTAssertEqual(ack, "PUBLISHED")
        XCTAssertEqual(dispatch.job.pageWork, 97_152_944)
        XCTAssertEqual(dispatch.job.completedPageSlices, 12_116)
        XCTAssertEqual(drawn.count, 100)
        var releaseCount = 0
        let built = try AppleBrushImageExperiment.create(renderer, dispatch, trackedSource: true,
                                                         onSourceRelease: { releaseCount += 1 })
        guard case .ready(let image) = built else { return XCTFail("Provider did not accept the full mixed frame") }
        view.frameImage = image
        view.setNeedsDisplay()
        try await eventually { view.drawCount > 0 }
        let shot = try XCTUnwrap(UIGraphicsImageRenderer(size: view.bounds.size).image { _ in
            XCTAssertTrue(view.drawHierarchy(in: view.bounds, afterScreenUpdates: true))
        }.cgImage)
        let sampled = try XCTUnwrap(CGContext(data: nil, width: shot.width, height: shot.height,
            bitsPerComponent: 8, bytesPerRow: shot.width * 4, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
        sampled.draw(shot, in: CGRect(x: 0, y: 0, width: shot.width, height: shot.height))
        let rgba = try XCTUnwrap(sampled.data).assumingMemoryBound(to: UInt8.self)
        var colors = Set<UInt32>()
        for y in stride(from: 0, to: 310, by: 7) {
            for x in stride(from: 208, to: 245, by: 2) {
                let offset = ((y * shot.height / 384) * shot.width + x * shot.width / 512) * 4
                let rgb = (UInt32(rgba[offset]) << 16) | (UInt32(rgba[offset + 1]) << 8) | UInt32(rgba[offset + 2])
                colors.insert(rgb)
            }
        }
        XCTAssertTrue(colors.contains(0xffffff))
        XCTAssertGreaterThan(colors.count, 12)
        var held: CGDataProvider?
        try image.retainSourceForTesting { held = $0 }
        XCTAssertNotNil(held)
        view.frameImage = nil
        XCTAssertFalse(try image.close())
        try renderer.close()
        XCTAssertGreaterThan(renderer.chargedBytes, 0)
        XCTAssertEqual(releaseCount, 0)
        held = nil
        try await eventually { renderer.isDrained && renderer.chargedBytes == 0 && releaseCount == 1 }
        print("NOTECORE_APPLE_MIXED_S2 sha=\(sha) originals=\(imageCount) mixed=\(drawn.count) work=\(dispatch.job.pageWork) slices=\(dispatch.job.completedPageSlices) colors=\(colors.count) windowDraws=\(view.drawCount) releases=\(releaseCount) charge=\(renderer.chargedBytes)")
    }

    @MainActor func testMixedS2ThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2ThroughOriginalPreviewModel()
    }

    @MainActor func testMixedS2PressureThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2ThroughOriginalPreviewModel(pressure: true)
    }

    @MainActor func testMixedS2NarrowPressurePageThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 4)
    }

    @MainActor func testMixedS2WidePressurePageThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 8)
    }

    @MainActor func testMixedS2EditsWidePressurePageThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 8, edit: true)
    }

    @MainActor func testMixedS2KeepsConsecutivePressureEditsVisible() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 8, burst: true)
    }

    @MainActor func testMixedS2ZoomDiscardsPendingPressureFrame() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 8, zoomDuringAppend: true)
    }

    @MainActor func testMixedS2KeepsThinPressureInReducedSampling() async throws {
        try await verifyMixedS2PressurePage(brushWidth: 16)
    }

    @MainActor private func verifyMixedS2PressurePage(brushWidth: Double, edit: Bool = false,
                                                     burst: Bool = false, zoomDuringAppend: Bool = false) async throws {
        let (root, artwork, originalCount, imageBytes, sha) = try readMixedS2Fixture(pressureWidth: brushWidth)
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-pressure-pages-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        let pausesReplacement = burst || zoomDuringAppend
        let started = DispatchSemaphore(value: 0)
        let advance = DispatchSemaphore(value: 1)
        let model = PreviewModel(directory: directory, beforeInkCompute: {
            started.signal()
            if pausesReplacement, advance.wait(timeout: .now() + 120) != .success { throw S2BodyReader.Failure.fixture }
        },
            observeWriteBoundary: { _ in XCTFail("Dense pressure preview wrote to storage") })
        var drawn = Set<String>()
        let note = try model.adoptMixedMemory(root, ink: makeMixedInk(artwork, imageBytes: imageBytes) { drawn.insert($0) })
        let thin = brushWidth == 16
        XCTAssertEqual(note.strokeCount, thin ? 10_002 : 10_000)
        XCTAssertEqual(note.stroke(index: 9999).brush.width, brushWidth)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive })
        let previousWindow = windowScene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: windowScene)
        let controller = UIViewController()
        let view = InkUIView(note: note)
        view.renderModel = model
        view.changed = { model.changed() }
        view.failed = { XCTFail($0) }
        view.frame = CGRect(x: 0, y: 0, width: 1024, height: 768)
        window.rootViewController = controller
        controller.view.addSubview(view)
        window.makeKeyAndVisible()
        view.contentScaleFactor = 1
        view.layoutIfNeeded(); view.setNeedsDisplay()
        defer {
            if pausesReplacement { advance.signal(); advance.signal() }
            note.cancelStroke()
            if model.current != nil { _ = model.finishMixedMemory(note) }
            _ = model.beginOwnerRetirement()
            window.isHidden = true
            previousWindow?.makeKey()
            try? FileManager.default.removeItem(at: directory)
        }

        func captureWindow() throws -> CGImage {
            let format = UIGraphicsImageRendererFormat(); format.scale = 1; format.preferredRange = .standard
            let image = UIGraphicsImageRenderer(size: view.bounds.size, format: format).image { _ in
                XCTAssertTrue(view.drawHierarchy(in: view.bounds, afterScreenUpdates: true))
            }
            return try XCTUnwrap(image.cgImage)
        }

        func hasVisibleInk() throws -> Bool {
            let v = view.viewport
            let cgImage = try captureWindow()
            if thin {
                let snapshot = try XCTUnwrap(CGContext(data: nil, width: cgImage.width, height: cgImage.height,
                    bitsPerComponent: 8, bytesPerRow: cgImage.width * 4, space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
                snapshot.draw(cgImage, in: CGRect(x: 0, y: 0, width: cgImage.width, height: cgImage.height))
                let bytes = try XCTUnwrap(snapshot.data).assumingMemoryBound(to: UInt8.self)
                var minGreen = 255, maxGreen = 0, minNeighbor = 255, minContrast = 255
                for x in 480..<544 {
                    let pixel = bytes.advanced(by: (354 * cgImage.width + x) * 4)
                    if pixel[0] < 240 || pixel[2] < 240 || pixel[1] > 205 {
                        XCTFail("Thin pressure pixel at \(x),354: \((0..<4).map { pixel[$0] })")
                        return false
                    }
                    let row = 390 + (x - 480) / 2
                    let affine = bytes.advanced(by: (row * cgImage.width + x) * 4)
                    let above = bytes[((row - 1) * cgImage.width + x) * 4 + 1]
                    let below = bytes[((row + 1) * cgImage.width + x) * 4 + 1]
                    let green = Int(affine[1]), neighbor = Int(min(above, below))
                    if affine[0] < 240 || affine[2] < 240 || !(176...230).contains(green) || neighbor - green < 10 {
                        XCTFail("Affine pressure pixel at \(x),\(row): \((0..<4).map { affine[$0] }), neighbors: \(above), \(below)")
                        return false
                    }
                    minGreen = min(minGreen, green); maxGreen = max(maxGreen, green)
                    minNeighbor = min(minNeighbor, neighbor); minContrast = min(minContrast, neighbor - green)
                }
                print("NOTECORE_APPLE_AFFINE_WINDOW minGreen=\(minGreen) maxGreen=\(maxGreen) " +
                      "minNeighbor=\(minNeighbor) minContrast=\(minContrast)")
            }
            for y in Int(v.offsetY + 900 * v.scale)...Int(v.offsetY + 1040 * v.scale) {
                for x in Int(v.offsetX + 2 * v.scale)...Int(v.offsetX + 14 * v.scale) {
                    let rgba = try pixel(cgImage, x, y)
                    if rgba[2] - rgba[0] >= 40 && rgba[0] < 170 { return true }
                }
            }
            return false
        }

        func measureAffineCapture(_ name: String, image: UIImage, scale: CGFloat, origin: CGPoint = .zero) throws {
            let cgImage = try XCTUnwrap(image.cgImage)
            let snapshot = try XCTUnwrap(CGContext(data: nil, width: cgImage.width, height: cgImage.height,
                bitsPerComponent: 8, bytesPerRow: cgImage.width * 4, space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue))
            snapshot.draw(cgImage, in: CGRect(x: 0, y: 0, width: cgImage.width, height: cgImage.height))
            let bytes = try XCTUnwrap(snapshot.data).assumingMemoryBound(to: UInt8.self)
            func green(_ x: Int, _ y: Int) throws -> Int {
                let column = Int((origin.x + CGFloat(x) + 0.5) * scale)
                let row = Int((origin.y + CGFloat(y) + 0.5) * scale)
                guard (0..<cgImage.width).contains(column), (0..<cgImage.height).contains(row) else {
                    throw S2BodyReader.Failure.fixture
                }
                return Int(bytes[(row * cgImage.width + column) * 4 + 1])
            }
            var greens = [Int](), neighbors = [Int](), contrasts = [Int]()
            for x in 480..<544 {
                let y = 390 + (x - 480) / 2
                let line = try green(x, y), edge = try min(green(x, y - 1), green(x, y + 1))
                greens.append(line); neighbors.append(edge); contrasts.append(edge - line)
            }
            let minGreen = try XCTUnwrap(greens.min()), maxGreen = try XCTUnwrap(greens.max())
            let minNeighbor = try XCTUnwrap(neighbors.min()), minContrast = try XCTUnwrap(contrasts.min())
            XCTAssertGreaterThanOrEqual(minContrast, 10, name)
            print("NOTECORE_APPLE_AFFINE_CAPTURE kind=\(name) scale=\(scale) minGreen=\(minGreen) " +
                  "maxGreen=\(maxGreen) minNeighbor=\(minNeighbor) minContrast=\(minContrast)")
        }

        let resize = brushWidth == 8 && !edit && !pausesReplacement
        try await eventually(timeout: 60) { model.inkFramePublications == 1 && model.inkFrameDraws > 0 }
        if thin {
            var providerData: Data?
            try model.retainInkSourceForTesting { provider in
                if let bytes = provider.data { providerData = bytes as Data }
            }
            let data = try XCTUnwrap(providerData)
            XCTAssertEqual(data.count, 1024 * 768 * 4)
            func rgba(_ x: Int, _ y: Int) -> [UInt8] {
                let start = (y * 1024 + x) * 4
                return Array(data[start..<(start + 4)])
            }
            for x in 480..<544 {
                let y = 390 + (x - 480) / 2
                XCTAssertEqual(rgba(x, y), [64, 0, 64, 64])
                XCTAssertEqual(rgba(x, y - 1), [0, 0, 0, 0])
                XCTAssertEqual(rgba(x, y + 1), [0, 0, 0, 0])
            }
            print("NOTECORE_APPLE_AFFINE_PROVIDER columns=64 blankAdjacent=128")
        }
        XCTAssertTrue(try hasVisibleInk(), "Committed ink missing from initial native window")
        if thin {
            let format = UIGraphicsImageRendererFormat(); format.scale = 1; format.preferredRange = .standard
            let capture = UIGraphicsImageRenderer(size: view.bounds.size, format: format)
            let direct = capture.image { _ in view.draw(view.bounds) }
            try measureAffineCapture("direct", image: direct, scale: 1)
            let backing = capture.image { view.layer.render(in: $0.cgContext) }
            try measureAffineCapture("layer", image: backing, scale: 1)
            let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
                .deletingLastPathComponent().deletingLastPathComponent()
            let captureDirectory = root.appendingPathComponent("build/c1-affine-screen-sampling")
            if FileManager.default.fileExists(atPath: captureDirectory.path) {
                // Keep the test window live while the host captures the simulator display.
                let screenshot = captureDirectory.appendingPathComponent("screen.png")
                try Data().write(to: captureDirectory.appendingPathComponent("ready"), options: .atomic)
                try await eventually(timeout: 30) { FileManager.default.fileExists(atPath: screenshot.path) }
                let deviceImage = try XCTUnwrap(UIImage(contentsOfFile: screenshot.path))
                let screenScale = deviceImage.size.width * deviceImage.scale / window.screen.bounds.width
                let origin = view.convert(CGPoint.zero, to: window.screen.coordinateSpace)
                try measureAffineCapture("system", image: deviceImage, scale: screenScale, origin: origin)
            }
        }
        if edit {
            func scenePoint(_ x: Double) -> CGPoint {
                CGPoint(x: (x - view.viewport.offsetX) / view.viewport.scale,
                        y: (354.5 - view.viewport.offsetY) / view.viewport.scale)
            }
            func isEditColor(_ rgba: [Int]) -> Bool {
                rgba[0] >= 224 && rgba[1] < 80 && rgba[2] < 80
            }
            let baseline = try pixel(captureWindow(), 505, 354)
            XCTAssertFalse(isEditColor(baseline))
            view.penColor = Int32(bitPattern: 0xffff2200)
            view.penWidth = 16
            view.penKind = .pressure
            XCTAssertTrue(view.beginInkForTesting(at: scenePoint(480), time: 1, pressure: 1))
            view.moveInkForTesting(to: scenePoint(525), time: 2, pressure: 1)
            XCTAssertTrue(note.hasActiveStroke && note.snapshot() === root)
            XCTAssertEqual(model.inkFramePublications, 1)
            let active = try pixel(captureWindow(), 505, 354)
            XCTAssertTrue(isEditColor(active), "Active pressure edit: \(active)")
            let initialDraws = model.inkFrameDraws
            view.endInkForTesting(at: scenePoint(540), time: 3, pressure: 1)
            XCTAssertFalse(note.hasActiveStroke || note.hasPendingStroke)
            XCTAssertEqual(model.revision, 2)
            XCTAssertEqual(note.totalStrokeCount, 10_001)
            let stroke = note.stroke(index: 10_000)
            XCTAssertEqual(stroke.brush.kind, .pressure)
            XCTAssertEqual((0..<stroke.samples.size).map { stroke.samples.pressure(index: $0) }, [1, 1, 1])
            try await eventually(timeout: 60) {
                model.inkFramePublications == 2 && model.inkFrameDraws > initialDraws
            }
            let committed = try pixel(captureWindow(), 505, 354)
            XCTAssertTrue(isEditColor(committed), "Committed pressure edit: \(committed)")
            XCTAssertTrue(try hasVisibleInk(), "Original pressure ink missing after commit")
            XCTAssertEqual(started.wait(timeout: .now()), .success)
            let observation: [String: Any] = ["sampleCount": stroke.samples.size, "probe": [505, 354],
                "baseline": baseline, "active": active, "committed": committed, "revision": note.snapshot().revision]
            let data = try JSONSerialization.data(withJSONObject: observation, options: [.sortedKeys])
            print("NOTECORE_APPLE_DENSE_PRESSURE_EDIT " + String(decoding: data, as: UTF8.self))
        }
        if pausesReplacement {
            let rows = [354, 408, 455]
            let red = [255, 34, 0, 255]
            func probes() throws -> [[Int]] {
                let image = try captureWindow()
                return try rows.map { try pixel(image, 505, $0) }
            }
            func commitStroke(row: Int, from revision: Int64) throws {
                func point(_ x: Double) -> CGPoint {
                    CGPoint(x: (x - view.viewport.offsetX) / view.viewport.scale,
                            y: (Double(row) + 0.5 - view.viewport.offsetY) / view.viewport.scale)
                }
                let baseline = try pixel(captureWindow(), 505, row)
                XCTAssertNotEqual(baseline, red)
                let start = revision * 10
                let previous = note.snapshot()
                view.penColor = Int32(bitPattern: 0xffff2200)
                view.penWidth = 16
                view.penKind = .pressure
                XCTAssertTrue(view.beginInkForTesting(at: point(480), time: start, pressure: 1))
                view.moveInkForTesting(to: point(525), time: start + 1, pressure: 1)
                XCTAssertTrue(note.hasActiveStroke && note.snapshot() === previous)
                XCTAssertEqual(try pixel(captureWindow(), 505, row), red)
                view.endInkForTesting(at: point(540), time: start + 2, pressure: 1)
                XCTAssertFalse(note.hasActiveStroke || note.hasPendingStroke)
                XCTAssertEqual(note.changeVersion, revision + 1)
                let stroke = note.stroke(index: note.strokeCount - 1)
                XCTAssertEqual(stroke.brush.kind, .pressure)
                XCTAssertEqual((0..<stroke.samples.size).map { stroke.samples.pressure(index: $0) }, [1, 1, 1])
            }
            XCTAssertEqual(started.wait(timeout: .now()), .success)
            try commitStroke(row: rows[0], from: 1)
            try await eventually(timeout: 60) { started.wait(timeout: .now()) == .success }
            if zoomDuringAppend {
                let beforeZoom = try pixel(captureWindow(), 505, rows[0])
                XCTAssertEqual(beforeZoom, red)
                let oldDraws = model.inkFrameDraws
                let scale = view.viewport.scale
                // Keep the probe anchored to the same scene point across the gesture.
                view.viewport.gesture(oldX: 505.5, oldY: 354.5, newX: 505.5, newY: 354.5, ratio: 1.125)
                XCTAssertGreaterThan(view.viewport.scale, scale)
                view.setNeedsDisplay()
                let waiting = try pixel(captureWindow(), 505, rows[0])
                XCTAssertEqual(waiting, [255, 255, 255, 255])
                XCTAssertEqual(model.inkFrameDraws, oldDraws)
                XCTAssertEqual(model.inkFramePublications, 1)
                advance.signal()
                try await eventually(timeout: 60) { started.wait(timeout: .now()) == .success }
                XCTAssertEqual(model.inkFramePublications, 1)
                advance.signal()
                try await eventually(timeout: 60) { model.inkFramePublications == 2 && model.inkFrameDraws > oldDraws }
                let afterZoom = try pixel(captureWindow(), 505, rows[0])
                XCTAssertEqual(afterZoom, red)
                let result: [String: Any] = ["beforeZoom": beforeZoom, "waiting": waiting,
                    "afterZoom": afterZoom, "revision": note.changeVersion]
                let data = try JSONSerialization.data(withJSONObject: result, options: [.sortedKeys])
                print("NOTECORE_APPLE_DENSE_PRESSURE_ZOOM " + String(decoding: data, as: UTF8.self))
            } else {
                try commitStroke(row: rows[1], from: 2)
                try commitStroke(row: rows[2], from: 3)
                XCTAssertEqual(model.inkFramePublications, 1)
                let beforePrefix = try probes()
                XCTAssertEqual(beforePrefix, Array(repeating: red, count: 3))
                XCTAssertTrue(try hasVisibleInk())
                advance.signal()
                try await eventually(timeout: 60) { started.wait(timeout: .now()) == .success }
                XCTAssertEqual(model.inkFramePublications, 2)
                let afterPrefix = try probes()
                XCTAssertEqual(afterPrefix, beforePrefix)
                XCTAssertTrue(try hasVisibleInk())
                advance.signal()
                try await eventually(timeout: 60) { model.inkFramePublications == 3 }
                let afterFinal = try probes()
                XCTAssertEqual(afterFinal, beforePrefix)
                XCTAssertTrue(try hasVisibleInk())
                let observation: [String: Any] = ["rows": rows, "beforePrefix": beforePrefix, "afterPrefix": afterPrefix,
                    "afterFinal": afterFinal, "revision": note.changeVersion]
                let data = try JSONSerialization.data(withJSONObject: observation, options: [.sortedKeys])
                print("NOTECORE_APPLE_DENSE_PRESSURE_BURST " + String(decoding: data, as: UTF8.self))
            }
        }
        if resize {
            let initialDraws = model.inkFrameDraws
            view.frame.size = CGSize(width: 960, height: 720)
            view.layoutIfNeeded(); view.setNeedsDisplay()
            try await eventually(timeout: 60) { model.inkFramePublications == 2 && model.inkFrameDraws > initialDraws }
            XCTAssertTrue(try hasVisibleInk(), "Committed ink missing after resize")
            XCTAssertEqual(started.wait(timeout: .now()), .success)
        }
        if !pausesReplacement { XCTAssertEqual(started.wait(timeout: .now()), .success) }
        XCTAssertEqual(started.wait(timeout: .now()), .timedOut)
        let final = note.snapshot()
        if edit || pausesReplacement {
            XCTAssertEqual(final.revision, burst ? 4 : 2)
            XCTAssertEqual(final.scene.objectCount, burst ? 10_103 : 10_101)
            root.scene.forEachSceneObject { object in
                XCTAssertTrue(final.scene.findObject(id: object.id) === object)
            }
        } else {
            XCTAssertTrue(final === root)
        }
        XCTAssertTrue(model.finishMixedMemory(note) === final)
        XCTAssertTrue(ControlledMixedToolSession.shared.requiresStagedPressure(note: note))
        try await eventually { !model.inkOwnerRetained && model.inkChargedBytes == 0 }
        XCTAssertEqual(drawn.count, 100)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), [])
        print("NOTECORE_APPLE_S2_PRESSURE_PAGE sha=\(sha) width=\(Int(brushWidth)) originals=\(originalCount) " +
              "strokes=\(note.totalStrokeCount) mixed=\(drawn.count) publications=\(model.inkFramePublications) " +
              "resized=\(resize ? 1 : 0) thinColumns=\(thin ? 64 : 0) affineColumns=\(thin ? 64 : 0) " +
              "charge=\(model.inkChargedBytes) files=0")
    }

    @MainActor func testMixedS2HighlighterThroughOriginalPreviewModel() async throws {
        try await verifyMixedS2ThroughOriginalPreviewModel(highlighter: true)
    }

    @MainActor func testMixedS2SQLiteThroughOriginalPreviewModel() async throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let seed = root.appendingPathComponent("build/s2-sqlite-apple-seed", isDirectory: true)
        try XCTSkipUnless(FileManager.default.fileExists(atPath: seed.appendingPathComponent("checkpoint.sqlite").path),
                          "Run the SQLite owner verifier to supply the pinned S2 database")
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-sqlite-s2-" + UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.copyItem(at: seed, to: folder)
        let handoff = MixedS2SnapshotHandoff(folder: folder,
            sha: "2c13f54f3747e1f1e62a1691cc6214f3fb215fe2f6a6a4ef7709546cac3dd524")
        try handoff.verifyRefusesDamagedOriginal()
        try handoff.verifyRefusesDamagedStage()
        try recordSQLiteHandoffMemory("before-stage")
        let (body, originals) = try handoff.open()
        try recordSQLiteHandoffMemory("staged")
        try await verifyMixedS2ThroughOriginalPreviewModel(body: body, originals: originals,
            whileProviderHeld: {
                try handoff.verifyPinned()
                try recordSQLiteHandoffMemory("provider-held")
            })
        try recordSQLiteHandoffMemory("provider-released")
        try handoff.release(originals)
        try recordSQLiteHandoffMemory("reader-released")
        print("NOTECORE_APPLE_SQLITE_OWNER bytes=29086022 segments=111 walBeforeOpen=0 pinnedWhileProviderHeld=16 eligibleAfterRelease=16 substitutedResourceRefused=1 damagedOriginalRefused=1 damagedStageRefused=1")
    }

    private func recordSQLiteHandoffMemory(_ phase: String) throws {
        var info = task_vm_info_data_t()
        let capacity = MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size
        var count = mach_msg_type_number_t(capacity)
        let status = withUnsafeMutablePointer(to: &info) { pointer in
            pointer.withMemoryRebound(to: integer_t.self, capacity: capacity) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        let offset = try XCTUnwrap(MemoryLayout<task_vm_info_data_t>.offset(of: \.phys_footprint))
        try require(status == KERN_SUCCESS && Int(count) * MemoryLayout<integer_t>.size >= offset + MemoryLayout<UInt64>.size
                    && info.phys_footprint > 0)
        print("NOTECORE_APPLE_SQLITE_MEMORY phase=\(phase) pid=\(getpid()) uptimeNs=\(DispatchTime.now().uptimeNanoseconds) " +
              "footprint=\(info.phys_footprint) resident=\(info.resident_size)")
    }

    @MainActor private func verifyMixedS2ThroughOriginalPreviewModel(body: URL? = nil, originals: [String: URL]? = nil,
        highlighter: Bool = false, pressure: Bool = false,
        whileProviderHeld: () throws -> Void = {}) async throws {
        let (root, artwork, imageCount, imageBytes, sha) = try readMixedS2Fixture(bodyURL: body, originalURLs: originals)
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("notecore-mixed-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        let model = PreviewModel(directory: directory, observeWriteBoundary: { _ in XCTFail("Mixed session wrote a preview file") })
        var drawn = Set<String>() // Worker writes, owner checks after the third frame is delivered.
        let note = try model.adoptMixedMemory(root, ink: makeMixedInk(artwork, imageBytes: imageBytes) { drawn.insert($0) })
        XCTAssertEqual(note.totalStrokeCount, 10_000)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive })
        let previousWindow = windowScene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: windowScene)
        let controller = UIViewController()
        let view = InkUIView(note: note)
        view.renderModel = model
        view.changed = { model.changed() }
        view.failed = { XCTFail($0) }
        view.penColor = Int32(bitPattern: 0xff00e000)
        view.penWidth = pressure ? 16 : 14
        view.penKind = pressure ? .pressure : (highlighter ? .highlighter : .monoline)
        view.frame = CGRect(x: 0, y: 0, width: 1024, height: 768)
        window.rootViewController = controller
        controller.view.addSubview(view)
        window.makeKeyAndVisible()
        view.contentScaleFactor = 1
        view.layoutIfNeeded(); view.setNeedsDisplay()
        defer {
            note.cancelStroke()
            _ = model.finishMixedMemory(note)
            _ = model.beginOwnerRetirement()
            window.isHidden = true
            previousWindow?.makeKey()
            try? FileManager.default.removeItem(at: directory)
        }

        func renderedPixel(_ point: CGPoint) throws -> [Int] {
            let format = UIGraphicsImageRendererFormat(); format.scale = 1; format.preferredRange = .standard
            let image = UIGraphicsImageRenderer(size: view.bounds.size, format: format).image { _ in
                XCTAssertTrue(view.drawHierarchy(in: view.bounds, afterScreenUpdates: true))
            }
            let x = Int(view.viewport.offsetX + point.x * view.viewport.scale)
            let y = Int(view.viewport.offsetY + point.y * view.viewport.scale)
            return try pixel(XCTUnwrap(image.cgImage), x, y)
        }
        try await eventually(timeout: 60) { model.inkFramePublications == 1 && model.inkFrameDraws > 0 }
        func inScene(_ x: Double, _ y: Double) -> CGPoint {
            CGPoint(x: (x - view.viewport.offsetX) / view.viewport.scale,
                    y: (y - view.viewport.offsetY) / view.viewport.scale)
        }
        let start = (pressure || highlighter) ? inScene(480, 354.5) : CGPoint(x: 140, y: 180)
        let end = (pressure || highlighter) ? inScene(545, 354.5) : CGPoint(x: 265, y: 180)
        let middle = pressure ? inScene(535.5, 354.5) : (highlighter ? inScene(512.5, 354.5) : CGPoint(x: 200, y: 180))
        let probes = pressure ? [inScene(490.5, 354.5), inScene(490.5, 356.5), inScene(535.5, 356.5), middle]
            : [inScene(510.5, 354.5), inScene(514.5, 354.5)]
        let green = [0, 224, 0, 255]
        func blended(_ background: [Int]) -> [Int] {
            zip(background, green).map { ($0 * 128 + $1 * 127 + 127) / 255 }
        }
        func agrees(_ actual: [[Int]], _ expected: [[Int]]) -> Bool {
            zip(actual, expected).allSatisfy { zip($0, $1).allSatisfy { abs($0 - $1) <= 6 } }
        }
        let initialWork = model.lastInkPageWork
        XCTAssertEqual(initialWork, 97_152_944)
        XCTAssertNotEqual(try renderedPixel(start), green)
        let background = (pressure || highlighter) ? try probes.map(renderedPixel) : []
        XCTAssertTrue(view.beginInkForTesting(at: start, time: 1, pressure: pressure ? 0 : 1))
        XCTAssertTrue(note.hasActiveStroke)
        XCTAssertNil(model.finishMixedMemory(note))
        XCTAssertEqual(note.changeVersion, 1)
        var active: [[Int]] = []
        if pressure {
            for i in 1...128 {
                view.moveInkForTesting(to: inScene(480 + 25 * Double(i) / 128, 354.5), time: Int64(i + 1), pressure: 0)
            }
            view.moveInkForTesting(to: inScene(520, 354.5), time: 130, pressure: 1)
            view.moveInkForTesting(to: inScene(540, 354.5), time: 131, pressure: 1)
            active = try probes.map(renderedPixel)
            XCTAssertTrue(agrees([active[1], active[3]], [background[1], green]), "Active pressure pixels: \(active)")
            for index in [0, 2] {
                XCTAssertGreaterThanOrEqual(background[index][0] - active[index][0], 150)
            }
        } else if highlighter {
            view.moveInkForTesting(to: end, time: 2)
            view.moveInkForTesting(to: inScene(488, 354.5), time: 3)
            active = try probes.map(renderedPixel)
            let once = background.map(blended)
            XCTAssertTrue(agrees(active, once), "Active highlighter: \(active) expected \(once)")
            XCTAssertFalse(agrees(active, once.map(blended)))
        } else {
            view.moveInkForTesting(to: middle, time: 2)
            XCTAssertEqual(try renderedPixel(CGPoint(x: 170, y: 180)), green)
        }
        view.endInkForTesting(at: end, time: pressure ? 132 : (highlighter ? 4 : 3))
        XCTAssertFalse(note.hasActiveStroke)
        XCTAssertEqual(note.changeVersion, 2)
        XCTAssertEqual(model.revision, 2)
        XCTAssertEqual(note.totalStrokeCount, 10_001)
        let stroke = note.stroke(index: 10_000)
        XCTAssertEqual(stroke.brush.kind, view.penKind)
        if pressure {
            XCTAssertEqual((0..<stroke.samples.size).map { stroke.samples.pressure(index: $0) },
                Array(repeating: Float(0), count: 129) + Array(repeating: Float(1), count: 3))
        }
        let after = note.snapshot()
        func mixedObjects(in scene: SceneSnapshot) -> [SceneObject] {
            var mixed = [SceneObject]()
            scene.forEachSceneObject { object in
                if !(object is StrokeObject) { mixed.append(object) }
            }
            return mixed
        }
        let beforeMixed = mixedObjects(in: root.scene), afterMixed = mixedObjects(in: after.scene)
        XCTAssertEqual(afterMixed.count, 100)
        for (before, updated) in zip(beforeMixed, afterMixed) { XCTAssertTrue(before === updated) }
        XCTAssertEqual(after.scene.objectCount, 10_101)
        model.prepareExport()
        XCTAssertNil(model.exportDocument)
        let initialDraws = model.inkFrameDraws
        try await eventually(timeout: 60) { model.inkFramePublications == 2 && model.inkFrameDraws > initialDraws }
        let updatedWork = model.lastInkPageWork
        XCTAssertGreaterThan(updatedWork, initialWork)
        if pressure {
            let committed = try probes.map(renderedPixel)
            XCTAssertTrue(agrees([committed[1], committed[3]], [background[1], green]))
            let edgeDelta = [0, 2].flatMap { index in
                zip(committed[index], active[index]).map { abs($0 - $1) }
            }.max() ?? 0
            XCTAssertLessThanOrEqual(edgeDelta, 16, "Committed pressure: \(committed) active \(active)")
            let points: [String: Any] = ["sampleCount": 132, "probes": [[490, 354], [490, 356], [535, 356], [535, 354]],
                "backgroundRgba": background, "activeRgba": active, "committedRgba": committed,
                "maxEdgeChannelDelta": edgeDelta]
            print("NOTECORE_APPLE_S2_PRESSURE " + String(decoding: try JSONSerialization.data(withJSONObject: points,
                options: [.sortedKeys]), as: UTF8.self))
        } else if highlighter {
            let committed = try probes.map(renderedPixel)
            XCTAssertTrue(agrees(committed, active), "Committed highlighter: \(committed) active \(active)")
            let pixels: [String: Any] = ["sampleXs": [510, 514], "alpha": 127, "retrace": true,
                                         "backgroundRgba": background, "activeRgba": active, "committedRgba": committed]
            let data = try JSONSerialization.data(withJSONObject: pixels, options: [.sortedKeys])
            print("NOTECORE_APPLE_HIGHLIGHTER " + String(decoding: data, as: UTF8.self))
        } else {
            XCTAssertEqual(try renderedPixel(middle), green)
        }

        let editedDraws = model.inkFrameDraws
        view.frame.size = CGSize(width: 960, height: 720)
        view.layoutIfNeeded(); view.setNeedsDisplay()
        try await eventually(timeout: 60) { model.inkFramePublications == 3 && model.inkFrameDraws > editedDraws }
        let resizedWork = model.lastInkPageWork
        XCTAssertLessThan(resizedWork, updatedWork)
        let resized = try renderedPixel(middle)
        if highlighter {
            XCTAssertGreaterThan(resized[1], resized[0] + 55)
            XCTAssertLessThan(resized[0], 165)
        } else {
            XCTAssertEqual(resized, green)
        }
        var held: CGDataProvider?
        try model.retainInkSourceForTesting { held = $0 }
        XCTAssertNotNil(held)
        XCTAssertTrue(model.finishMixedMemory(note) === after)
        XCTAssertNil(model.current)
        XCTAssertGreaterThan(model.inkChargedBytes, 0)
        try whileProviderHeld()
        held = nil
        try await eventually { !model.inkOwnerRetained && model.inkChargedBytes == 0 }
        XCTAssertEqual(model.ownerRetirementStatus.pendingWrites, 0)
        XCTAssertEqual(drawn.count, 100)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: directory.path), [])
        print("NOTECORE_APPLE_MIXED_OWNER sha=\(sha) originals=\(imageCount) mixed=\(afterMixed.count) " +
              "strokes=\(Int(after.scene.objectCount) - afterMixed.count) revision=\(after.revision) publications=\(model.inkFramePublications) " +
              "initialWork=\(initialWork) updatedWork=\(updatedWork) resizedWork=\(resizedWork) " +
              "windowDraws=\(model.inkFrameDraws) charge=\(model.inkChargedBytes) files=0")
    }

}
