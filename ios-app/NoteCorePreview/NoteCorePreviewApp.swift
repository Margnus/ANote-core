import Foundation
import SwiftUI
import UniformTypeIdentifiers
import NoteCanvasPrototype

struct PreviewBackup: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        self.data = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}

private enum PreparedCatalog { case complete([LocalNote], [LocalFolder], [LocalTrashedFolderGroup]), capacity, invalidQuery }

private enum PreparedExport { case ready(PreviewBackup), capacity }

private enum NotebookAdoptionFailure: Error {
    case inputCapacity, documentCapacity

    static func error(for failure: PreviewOpenFailure?) -> Error {
        switch failure {
        case .inputCapacity: return Self.inputCapacity
        case .documentCapacity: return Self.documentCapacity
        default: return CocoaError(.fileReadCorruptFile)
        }
    }

    var message: String {
        switch self {
        case .inputCapacity: return "未提交笔迹超过当前恢复容量，原文件仍保留"
        case .documentCapacity: return "笔记超过当前编辑容量，原文件仍保留"
        }
    }
}

struct LocalNote: Identifiable, Equatable {
    let id: String
    let title: String
    let date: Date
    var trashed = false
    var version: Int64? = nil
    var deletedAt: Date? = nil
    var folderId: String? = nil
    var favorite = false
}
enum ReadingPositionStatus: Equatable { case unloaded, loading, ready, corrupt }

func sameReadingPositionCoordinates(_ first: String, _ second: String) -> Bool {
    let a = first.split(separator: "|", maxSplits: 9, omittingEmptySubsequences: false)
    let b = second.split(separator: "|", maxSplits: 9, omittingEmptySubsequences: false)
    guard a.count == 9, b.count == 9, a[0] == "NCRP1", b[0] == "NCRP1" else { return false }
    return a[2..<8].elementsEqual(b[2..<8])
}

private struct DeferredReadingPositionTarget {
    let pageId: String
    let layerId: String
    let pageWidth: Double
    let pageHeight: Double
    let viewWidth: Double
    let viewHeight: Double
    let centerX: Double
    let centerY: Double
    let zoom: Double

    func encode(space: String, documentId: String, previous: String?) -> String? {
        guard (1.0...1e7).contains(viewWidth), (1.0...1e7).contains(viewHeight),
              (1.0...14_400.0).contains(pageWidth), (1.0...14_400.0).contains(pageHeight),
              centerX.isFinite, centerY.isFinite, zoom.isFinite else { return nil }
        let page = PageDescriptor(id: PageId(value: pageId), layerId: LayerId(value: layerId),
                                  width: pageWidth, height: pageHeight, paper: .blank, contentRevision: 0)
        let tempRoot = DocumentRoot.companion.compose(
            title: "tmp",
            scene: SceneSnapshot.companion.empty(id: SceneId(value: documentId)),
            pages: [page]
        )
        guard let snapshot = try? PagedPreviewSnapshot.companion.fromRoot(root: tempRoot),
              let tempNote = PagedPreviewNotebook.companion.openRecovery(
                snapshot: snapshot, sessionNonce: "position-deferred",
                budget: DocumentBudget.companion.validated(
                    maxPages: 16, maxObjects: 64, liveBytes: 1024 * 1024,
                    journalEntries: 64, journalBytes: 1024 * 1024, identityBytes: 1024 * 1024,
                    historyEntries: 16, historyBytes: 1024 * 1024, inputBytes: 64 * 1024).budget!,
                ownerCheck: { precondition(Thread.isMainThread) }
              ).notebook else { return nil }
        defer { _ = tempNote.retire() }
        let tempViewport = PreviewViewport()
        tempViewport.configurePage(width: pageWidth, height: pageHeight)
        tempViewport.resize(width: viewWidth, height: viewHeight)
        tempViewport.reset()
        let x = viewWidth / 2.0, y = viewHeight / 2.0
        tempViewport.gesture(oldX: x, oldY: y, newX: x, newY: y, ratio: zoom)
        let saved = tempViewport.toView(x: min(pageWidth, max(0.0, centerX)), y: min(pageHeight, max(0.0, centerY)))
        tempViewport.gesture(oldX: saved.x, oldY: saved.y, newX: x, newY: y, ratio: 1.0)
        return PreviewReadingPosition.shared.capture(space: space, note: tempNote, viewport: tempViewport, previous: previous)
    }

    static func capture(from note: PagedPreviewNotebook, viewport: PreviewViewport) -> DeferredReadingPositionTarget? {
        guard !note.hasActiveStroke, !note.hasPendingStroke,
              (1.0...1e7).contains(viewport.width), (1.0...1e7).contains(viewport.height),
              viewport.scale > 0 else { return nil }
        let page = note.currentPage
        guard viewport.pageWidth == page.width, viewport.pageHeight == page.height else { return nil }
        let center = viewport.toScene(x: viewport.width / 2.0, y: viewport.height / 2.0)
        guard center.x.isFinite, center.y.isFinite, viewport.zoom.isFinite else { return nil }
        return DeferredReadingPositionTarget(
            pageId: page.id.value, layerId: page.layerId.value,
            pageWidth: page.width, pageHeight: page.height,
            viewWidth: viewport.width, viewHeight: viewport.height,
            centerX: center.x, centerY: center.y, zoom: viewport.zoom
        )
    }
}

private final class ReadingPositionSlot {
    var status: ReadingPositionStatus = .unloaded
    var confirmedRecord: String?
    var inFlightWrite: String?
    var lastAttemptedRecord: String?
    var dirtyAfterInFlight = false
    var pendingRestoreRecord: String?
    var restoreSettled = false
    var needsReload = false
    var pendingRetry = false
    var deferredTarget: DeferredReadingPositionTarget?
}

private final class ReadingPositionBinding {
    let identity: UUID
    let documentId: String
    weak var note: PagedPreviewNotebook?
    weak var viewport: PreviewViewport?
    let onLoaded: (() -> Void)?

    init(identity: UUID, documentId: String, note: PagedPreviewNotebook, viewport: PreviewViewport, onLoaded: (() -> Void)?) {
        self.identity = identity
        self.documentId = documentId
        self.note = note
        self.viewport = viewport
        self.onLoaded = onLoaded
    }
}

private enum ReadingPositionIoRead {
    case result(PreviewStore.ReadingPositionReadResult)
    case failed
}

private struct OpenedDocumentPayload {
    let reading: LocalRecoveryRead
    let position: ReadingPositionIoRead?
}

enum PreviewOwnerRetirementRequest { case started, alreadyRetiring, retired, inputPending, transferPending, saveRejected, windowPending }
enum PreviewEditorDeparture { case detached, documentClosed, retryRequired, stale }
enum PreviewOwnerPhase { case active, retiring, retired }
struct PreviewOwnerRetirementStatus {
    let phase: PreviewOwnerPhase
    let pendingWrites: Int
    let inFlightWrites: Int
    let retryRequired: Int
    let renderBytes: Int64
    let workerStopped: Bool
}

enum LibraryViewMode: String, Equatable {
    case list
    case grid
}

final class LibraryViewModeStore {
    private let defaults: UserDefaults
    private let key = "notecore-preview-library.view-mode-v1"
    init(defaults: UserDefaults = .standard) { self.defaults = defaults }
    func load() -> LibraryViewMode {
        guard let raw = defaults.string(forKey: key), let mode = LibraryViewMode(rawValue: raw) else {
            return .list
        }
        return mode
    }
    func save(_ mode: LibraryViewMode) {
        defaults.set(mode.rawValue, forKey: key)
    }
}

final class PreviewModel: ObservableObject {
    @Published private(set) var notes: [LocalNote] = []
    @Published private(set) var folders: [LocalFolder] = []
    @Published private(set) var trashedFolderGroups: [LocalTrashedFolderGroup] = []
    @Published var libraryFolderFilter: LibraryFolderFilter = .any
    @Published var libraryFavoritesOnly = false
    @Published var librarySort: LibrarySortOrder = .updatedDesc
    @Published private(set) var libraryViewMode: LibraryViewMode
    @Published private(set) var librarySearchQuery = ""
    @Published private(set) var searchError = false
    @Published var catalogError = false
    @Published private(set) var current: PagedPreviewNotebook?
    @Published var status = ""
    @Published var revision: Int64 = 0
    @Published private(set) var exportDocument: PreviewBackup? {
        didSet {
            if oldValue != nil && exportDocument == nil {
                pumpWrites(); retryInkAfterCapacityChange()
            }
        }
    }
    private let catalogResultByteLimit: Int64
    var catalogRetainedByteCharge: Int64 {
        precondition(Thread.isMainThread)
        return PreviewCatalogBudget.shared.resultByteCharge(rows: Int32(notes.count),
            textCodeUnits: notes.reduce(0) { $0 + Int64($1.id.utf16.count + $1.title.utf16.count) })
    }
    private let exportResultByteLimit: Int
    var exportRetainedByteCharge: Int {
        precondition(Thread.isMainThread)
        return exportDocument.map { 512 + $0.data.count } ?? 0
    }
    func finishExport() {
        precondition(Thread.isMainThread)
        let cancelledRequest = exportRequest != nil
        exportEditor = nil; exportRequest = nil
        exportDocument = nil
        // Sheet dismissal may have no result callback. Do not leave a finished export "preparing".
        // A matching success/failure callback supplies its own outcome after this cleanup.
        if cancelledRequest { status = "导出已取消，原笔记仍保留" }
    }
    func finishEditorExport(_ identity: UUID, request: UUID?) {
        precondition(Thread.isMainThread)
        if let request, exportEditor == identity, exportRequest == request { finishExport() }
    }
    @Published var transferBusy = false
    private let directory: URL
    private(set) lazy var imageStore = ImageResourceStore(baseDirectory: directory)
    private let beforeInkCompute: () throws -> Void
    private let inkReleaseBoundary: (Bool) throws -> Void
    private let ledger = PreviewSaveLedger(maxDocuments: 8, byteBudget: 32 * 1024 * 1024,
        ownerCheck: { precondition(Thread.isMainThread) })
    private let storageWorkBytes: Int64
    // Identity-only saved shortcut; the authority/ledger own content while it is needed.
    private weak var savedRoot: DocumentRoot?
    private weak var savedPending: DocumentCommandCanvas?
    private let documentBudget: DocumentBudget?
    private var navigationEpoch: Int64 = 0
    private lazy var executor = try! AppleBoundedOwnerExecutor(maxEntries: 16, maxBytes: storageWorkBytes,
        retainedOwnerBytes: { [weak self] in Int64(self?.exportRetainedByteCharge ?? 0) },
        onOwnerProgress: { [weak self] in self?.inkOwnerProgress(); self?.pumpWrites(); self?.advanceOwnerRetirement() })
    private var ownerRetiring = false
    private var ownerRetired = false
    private var ownerStopRequested = false
    private var editors = Set<UUID>()
    var editorCount: Int { precondition(Thread.isMainThread); return editors.count }
    private(set) var exportEditor: UUID?
    private(set) var exportRequest: UUID?
    // Explicit service lifetime: ARC reference loss is not a close/release receipt.
    // The caller must retain a route to this owner and explicitly retire it.
    private var ownerKeepAlive: PreviewModel?
    private var retirementObserver: ((PreviewOwnerRetirementStatus) -> Void)?
    private var positionSlots: [String: ReadingPositionSlot] = [:]
    private var positionBinding: ReadingPositionBinding?
    private var positionDebounceWorkItem: DispatchWorkItem?
    private let beforeReadingPositionCommit: (() throws -> Void)?
    private let readingPositionDebounceInterval: TimeInterval
    private static let readingPositionWorkBytes: Int64 = 16 * 1024
    private static let libraryOrgWorkBytes: Int64 = 16 * 1024
    private static let readingPositionWorkspaceId = "local"
    private var libraryFilterEpoch: Int64 = 0
    private var knownNoteMetadata: [String: (folderId: String?, favorite: Bool)] = [:]
    private let viewModeStore: LibraryViewModeStore
    var ownerRetirementStatus: PreviewOwnerRetirementStatus {
        precondition(Thread.isMainThread)
        let saves = ledger.states()
        return PreviewOwnerRetirementStatus(phase: ownerRetired ? .retired : ownerRetiring ? .retiring : .active,
            pendingWrites: saves.count, inFlightWrites: saves.filter { $0.inFlight }.count,
            retryRequired: saves.filter { $0.retryRequired }.count,
            renderBytes: inkChargedBytes, workerStopped: (try! executor.status()).workerStopped)
    }
    @discardableResult func beginOwnerRetirement(
        onRetired: ((PreviewOwnerRetirementStatus) -> Void)? = nil
    ) -> PreviewOwnerRetirementRequest {
        precondition(Thread.isMainThread)
        if ownerRetired { return .retired }
        if ownerRetiring { return .alreadyRetiring }
        if !editors.isEmpty { return .windowPending }
        if current?.hasActiveStroke == true || current?.hasPendingStroke == true { return .inputPending }
        if transferBusy || exportDocument != nil { return .transferPending }
        guard current?.isMixedMemoryPreview != true, save() else { return .saveRejected }
        cancelScheduledReadingPositionCapture()
        flushReadingPositionNow()
        // No more document/transfer admission; accepted IO still uses the same worker and ledger.
        ownerRetiring = true; retirementObserver = onRetired
        precondition(current?.retire() ?? true)
        navigationEpoch += 1; current = nil; savedRoot = nil
        retireInk(); inkView = nil
        advanceOwnerRetirement()
        return .started
    }
    @discardableResult func retryRetainedWrites() -> Bool {
        precondition(Thread.isMainThread)
        guard !ownerRetired && !ownerStopRequested else { return false }
        for entry in ledger.states() where entry.retryRequired {
            guard ledger.offer(snapshot: entry.snapshot) == .accepted else { return false }
        }
        pumpWrites(); advanceOwnerRetirement(); return true
    }
    private func advanceOwnerRetirement() {
        precondition(Thread.isMainThread)
        guard ownerRetiring && !ownerRetired else { return }
        let worker = try! executor.status()
        guard ledger.states().isEmpty, inkRenderer == nil, inkImage == nil, priorInkImage == nil,
              worker.entries.isEmpty else { return }
        if !ownerStopRequested { ownerStopRequested = true; try! executor.stopAccepting() }
        guard (try! executor.status()).isDrained else { return }
        ownerRetired = true
        notes = []
        folders = []
        trashedFolderGroups = []
        let observer = retirementObserver; retirementObserver = nil
        observer?(ownerRetirementStatus)
        ownerKeepAlive = nil
    }
    private struct InkFrameKey: Equatable {
        let document: String
        let page: String
        let revision: Int64
        let surface: UUID
        let width: Int32
        let height: Int32
        let originX: Double
        let originY: Double
        let pixelSize: Double
        var rect: CGRect { CGRect(x: originX, y: originY, width: Double(width) * pixelSize, height: Double(height) * pixelSize) }
        func atRevision(_ value: Int64) -> InkFrameKey {
            InkFrameKey(document: document, page: page, revision: value, surface: surface,
                        width: width, height: height, originX: originX, originY: originY, pixelSize: pixelSize)
        }
    }
    private struct AppendedInk {
        let revision: Int64
        let renderer: NativeBrushRenderer
        let vertices: Int
    }
    private struct CommittedAppends {
        var key: InkFrameKey
        var strokes: [AppendedInk] = []
    }
    // One render responsibility may outlive its view. No retiring payload queue or new worker.
    private var mixedMemoryInk: AppleMixedMemoryInk?
    private var inkRenderer: AppleBrushRenderExperiment?
    private var inkImage: AppleBrushImageExperiment?
    private var inkImagePresented = false
    private var priorInkImage: AppleBrushImageExperiment?
    private var committedAppends: CommittedAppends?
    private var inkPending: AppleBrushDispatchExperiment?
    private var inkKey: InkFrameKey?
    private var inkAttempt: InkFrameKey?
    private var inkGeneration: Int64 = 0
    private var inkLoggedGeneration: Int64 = -1
    private var inkRetiring = false
    private var inkRetryOnProgress = false
    private weak var inkView: InkUIView?
    private(set) var inkFramePublications = 0
    private(set) var inkFrameDraws = 0
    #if DEBUG
    private(set) var lastInkPageWork: Int64 = 0
    #endif
    private(set) var inkRejectedTargets = 0
    var inkChargedBytes: Int64 { precondition(Thread.isMainThread); return inkRenderer?.chargedBytes ?? 0 }
    var inkOwnerRetained: Bool { precondition(Thread.isMainThread); return inkRenderer != nil }

    /// Called only on the model owner after the shared executor's finite drain has returned.
    private func inkOwnerProgress() {
        guard let renderer = inkRenderer else { return }
        // The model owner is still alive; retire a vanished presentation endpoint before settling late output.
        // This does not transfer a pool or acknowledge a missing native release.
        if !inkRetiring && inkView == nil { retireInk() }
        _ = try! renderer.settleAfterDrain { [self] item, ack in
            guard item === inkPending else { return }
            inkPending = nil
            guard !inkRetiring, ack == "PUBLISHED", let key = inkKey, key == inkAttempt,
                  let view = inkView, let currentKey = inkFrameKey(note: view.note, view: view),
                  isInkPrefix(key, of: currentKey) else {
                if committedAppends != nil { retireInk() }
                return
            }
            #if DEBUG
            lastInkPageWork = item.job.pageWork
            let imageStartedAt = DispatchTime.now().uptimeNanoseconds
            #endif
            let imageBuild = try! AppleBrushImageExperiment.create(renderer, item, trackedSource: true,
                onSourceRelease: { [weak self] in self?.inkSourceReleased() }, releaseBoundary: inkReleaseBoundary)
            #if DEBUG
            if item.job.completedPageSlices > 0 {
                NSLog("NOTECORE_RENDER staged-image-build imageBuildNs=%llu",
                    DispatchTime.now().uptimeNanoseconds - imageStartedAt)
            }
            #endif
            switch imageBuild {
            case .ready(let image): inkImage = image; inkImagePresented = false; inkFramePublications += 1
            case .cleanupRequired(let image):
                inkImage = image // Retain UNKNOWN and its charge.
                if committedAppends != nil { retireInk() }
            case .rejected:
                if committedAppends != nil { retireInk() }
            }
        }
        if inkRetiring && renderer.isDrained {
            inkRenderer = nil; inkRetiring = false
            logInkDrained()
        }
        retryInkAfterCapacityChange()
    }
    private func retryInkAfterCapacityChange() {
        if inkRetryOnProgress { inkRetryOnProgress = false; inkAttempt = nil }
        inkView?.setNeedsDisplay()
    }
    private func inkSourceReleased() {
        precondition(Thread.isMainThread)
        if inkImage?.released == true { inkImage = nil; inkImagePresented = false }
        if priorInkImage?.released == true { priorInkImage = nil }
        #if DEBUG
        NSLog("NOTECORE_RENDER source-released charged=%lld", inkChargedBytes)
        #endif
        inkOwnerProgress()
        advanceOwnerRetirement()
    }
    func detachInk(surface: UUID) {
        precondition(Thread.isMainThread)
        guard inkView?.surfaceIdentity == surface else { return }
        retireInk(); inkView = nil
    }
    private func retireInk() {
        precondition(Thread.isMainThread)
        inkKey = nil; inkAttempt = nil; inkPending = nil; inkRetryOnProgress = false
        committedAppends = nil; inkImagePresented = false
        if let image = inkImage, (try! image.close()) { inkImage = nil }
        if let image = priorInkImage, (try! image.close()) { priorInkImage = nil }
        if let renderer = inkRenderer {
            inkRetiring = true; try! renderer.close()
            if renderer.isDrained { inkRenderer = nil; inkRetiring = false; logInkDrained() }
        }
    }
    private func logInkDrained() {
        #if DEBUG
        NSLog("NOTECORE_RENDER owner-drained charged=%lld", inkChargedBytes)
        #endif
    }
    #if DEBUG
    func retainInkSourceForTesting(_ retain: (CGDataProvider) -> Void) throws {
        try inkImage?.retainSourceForTesting(retain)
    }
    #endif
    func resumeFromBackground() { precondition(Thread.isMainThread); inkView?.setNeedsDisplay() }
    @discardableResult func reconcileInkRelease() -> Bool {
        precondition(Thread.isMainThread)
        let currentReleased = inkImage.map { try! $0.reconcileReleased() } ?? false
        let priorReleased = priorInkImage.map { try! $0.reconcileReleased() } ?? false
        guard currentReleased || priorReleased else { return false }
        if currentReleased { inkImage = nil; inkImagePresented = false }
        if priorReleased { priorInkImage = nil }
        inkOwnerProgress(); advanceOwnerRetirement(); return true
    }

    private func inkFrameKey(note: PagedPreviewNotebook, view: InkUIView) -> InkFrameKey? {
        guard current === note else { return nil }
        let viewport = view.viewport, density = Double(view.contentScaleFactor)
        let width = ceil(view.bounds.width * density), height = ceil(view.bounds.height * density)
        let pixelSize = 1 / (viewport.scale * density)
        guard width.isFinite, height.isFinite, width >= 1, height >= 1, width <= 4096, height <= 4096,
              width * height <= 4194304, pixelSize.isFinite, pixelSize >= 0.0001, pixelSize <= 1e6 else { return nil }
        return InkFrameKey(document: note.documentId, page: note.currentPageId.value, revision: note.changeVersion,
            surface: view.surfaceIdentity, width: Int32(width), height: Int32(height),
            originX: -viewport.offsetX / viewport.scale, originY: -viewport.offsetY / viewport.scale, pixelSize: pixelSize)
    }

    private func isInkPrefix(_ key: InkFrameKey, of current: InkFrameKey) -> Bool {
        key == current || (committedAppends?.key == current && key.revision < current.revision
                            && key == current.atRevision(key.revision))
    }

    func retainCommittedAppend(view: InkUIView, previousRevision: Int64) {
        precondition(Thread.isMainThread)
        let note = view.note
        guard inkView === view, !inkRetiring, inkImagePresented || committedAppends != nil,
              ControlledMixedToolSession.shared.requiresStagedPressure(note: note), let key = inkFrameKey(note: note, view: view),
              previousRevision == key.revision - 1,
              (committedAppends?.key ?? inkKey) == key.atRevision(previousRevision),
              let plans = ControlledMixedToolSession.shared.committedPressurePlans(
                  stroke: note.stroke(index: note.strokeCount - 1)) else { return }
        let vertices = plans.reduce(0) { $0 + Int($1.vertexCount) }
        // The same total contour limit as the existing native pressure path applies to the suffix.
        let retainedVertices = committedAppends?.strokes.reduce(0) { $0 + $1.vertices } ?? 0
        guard vertices <= 400_000 - retainedVertices else { return }
        if committedAppends == nil { committedAppends = CommittedAppends(key: key) }
        committedAppends?.key = key
        committedAppends?.strokes.append(AppendedInk(revision: key.revision,
                                                   renderer: NativeBrushRenderer(plans: plans), vertices: vertices))
    }

    func drawCommittedAppends(in context: CGContext) {
        committedAppends?.strokes.forEach { $0.renderer.draw(in: context) }
    }

    /// Only the callback-tracked provider holder is eligible for UIKit presentation.
    func drawCommittedInk(_ context: CGContext, note: PagedPreviewNotebook, view: InkUIView) -> Bool {
        precondition(Thread.isMainThread)
        guard current === note else { return false }
        if inkView !== view {
            retireInk(); inkView = view
        }
        guard let key = inkFrameKey(note: note, view: view) else {
            if committedAppends != nil { retireInk() }
            return false
        }
        if inkRetiring { return false } // A new document cannot create another pool before the old owner drains.
        let appending = committedAppends?.key == key
        if !appending && (committedAppends != nil || (priorInkImage != nil && key != inkKey)) {
            retireInk(); return false
        }
        let canAdvance = inkPending == nil && priorInkImage == nil && (inkImage == nil || inkImagePresented)
        if key != inkKey && (!appending || canAdvance) {
            guard inkGeneration < Int64.max else { return false }
            inkGeneration += 1; inkKey = key; inkAttempt = nil; inkPending = nil
            if let image = inkImage {
                if appending { priorInkImage = image }
                else if !(try! image.close()) { retireInk(); return false }
                inkImage = nil
                inkImagePresented = false
            }
            let root = note.snapshot()
            let frame = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision, viewportVersion: inkGeneration,
                sessionGeneration: navigationEpoch, surfaceGeneration: inkGeneration, requestSequence: inkGeneration)
            if let renderer = inkRenderer { try! renderer.expect(frame, layer: note.currentPage.layerId) }
            else {
                inkRenderer = try! AppleBrushRenderExperiment(frame: frame, layer: note.currentPage.layerId,
                    totalBytes: 64 * 1024 * 1024, maxJobs: 2, residentBytes: 48 * 1024 * 1024, sharedExecutor: executor)
            }
        }
        if let image = inkImage, let imageKey = inkAttempt, isInkPrefix(imageKey, of: key) {
            context.saveGState()
            context.translateBy(x: imageKey.rect.minX, y: imageKey.rect.maxY); context.scaleBy(x: 1, y: -1)
            let drawn = try! image.drawUIKit(context, in: CGRect(origin: .zero, size: imageKey.rect.size))
            context.restoreGState()
            if drawn {
                if !inkImagePresented {
                    inkImagePresented = true
                    if let prior = priorInkImage, (try! prior.close()) { priorInkImage = nil }
                    committedAppends?.strokes.removeAll { $0.revision <= imageKey.revision }
                    if committedAppends?.strokes.isEmpty == true { committedAppends = nil }
                    #if DEBUG
                    if let remaining = committedAppends?.strokes.count {
                        NSLog("NOTECORE_RENDER append-prefix revision=%lld suffix=%ld", imageKey.revision, remaining)
                    }
                    #endif
                    if committedAppends != nil {
                        // UIKit can consume an invalidation made while drawing the prefix.
                        DispatchQueue.main.async { [weak self, weak view] in
                            guard let self, let view, self.inkView === view,
                                  self.committedAppends != nil else { return }
                            view.setNeedsDisplay()
                        }
                    }
                }
                inkFrameDraws += 1
                #if DEBUG
                if inkLoggedGeneration != inkGeneration {
                    inkLoggedGeneration = inkGeneration
                    NSLog("NOTECORE_RENDER frame-presented w=%ld h=%ld charged=%lld bitmap=%d source=provider", Int(key.width), Int(key.height), inkChargedBytes, context.data == nil ? 0 : 1)
                }
                #endif
                return true
            }
        }
        if inkKey == key, inkAttempt != key, let renderer = inkRenderer {
            inkAttempt = key
            let root = note.snapshot()
            let frame = FrameToken(sceneId: root.scene.id, sceneRevision: root.scene.revision, viewportVersion: inkGeneration,
                sessionGeneration: navigationEpoch, surfaceGeneration: inkGeneration, requestSequence: inkGeneration)
            inkPending = try! renderer.submitPage(scene: root.scene, frame: frame, layer: note.currentPage.layerId,
                originX: key.originX, originY: key.originY, width: key.width, height: key.height, pixelSize: key.pixelSize,
                nativeAllowance: Int64(key.width) * Int64(key.height) * 8, workingBytes: 2 * 1024 * 1024,
                maxEdgeTests: 100000000, staged: note.isMixedMemoryPreview || root.scene.objectCount > 256,
                mixed: mixedMemoryInk?.raster, retryAtLowerSampling: true, beforeCompute: beforeInkCompute)
            inkRetryOnProgress = inkPending == nil
            if inkPending == nil && appending { retireInk(); return false }
        }
        if appending, let prior = priorInkImage {
            context.saveGState()
            context.translateBy(x: key.rect.minX, y: key.rect.maxY); context.scaleBy(x: 1, y: -1)
            let drawn = try! prior.drawUIKitAppendBase(context, in: CGRect(origin: .zero, size: key.rect.size))
            context.restoreGState()
            return drawn
        }
        return false
    }
    private let observeWriteBoundary: (PreviewWriteBoundary) -> Void
    private let beforeOpenRead: () throws -> Void
    init(directory: URL? = nil, beforeInkCompute: @escaping () throws -> Void = {},
         inkReleaseBoundary: @escaping (Bool) throws -> Void = { _ in }, documentBudget: DocumentBudget? = nil,
         storageWorkBytes: Int64 = 256 * 1024 * 1024, exportResultByteLimit: Int = 32 * 1024 * 1024, catalogResultByteLimit: Int64 = 2 * 1024 * 1024, beforeOpenRead: @escaping () throws -> Void = {}, observeWriteBoundary: @escaping (PreviewWriteBoundary) -> Void = { _ in },
         beforeReadingPositionCommit: (() throws -> Void)? = nil, readingPositionDebounceInterval: TimeInterval = 0.35,
         viewModeDefaults: UserDefaults = .standard) {
        precondition(Thread.isMainThread)
        precondition(storageWorkBytes > 0)
        self.storageWorkBytes = storageWorkBytes
        precondition(exportResultByteLimit >= 0)
        precondition(catalogResultByteLimit >= 0)
        self.catalogResultByteLimit = catalogResultByteLimit
        self.exportResultByteLimit = exportResultByteLimit
        self.beforeOpenRead = beforeOpenRead
        self.observeWriteBoundary = observeWriteBoundary
        self.beforeReadingPositionCommit = beforeReadingPositionCommit
        self.readingPositionDebounceInterval = max(0, readingPositionDebounceInterval)
        self.documentBudget = documentBudget
        self.beforeInkCompute = beforeInkCompute; self.inkReleaseBoundary = inkReleaseBoundary
        self.viewModeStore = LibraryViewModeStore(defaults: viewModeDefaults)
        self.libraryViewMode = self.viewModeStore.load()
        self.directory = directory ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("PreviewNotes", isDirectory: true)
        ownerKeepAlive = self
        refresh()
    }
    private static func file(_ id: String, directory: URL) -> URL {
        precondition(PreviewFileIO.isLocalDocumentId(id))
        return directory.appendingPathComponent(id).appendingPathExtension("ncp")
    }
    private func request<Input, Output>(input: Input, bytes: Int64, compute: @escaping (Input) throws -> Output,
                                       rejected: () -> Void, receive: @escaping (AppleWorkResult<Output>) -> Void) {
        let admission = try! executor.submit(input: input, chargedBytes: bytes, compute: compute, receive: { _, result in
            receive(result); return .acknowledged
        })
        if case .rejected = admission { rejected() }
    }
    private var previewBudget: DocumentBudget {
        documentBudget ?? DocumentBudget.companion.validated(maxPages: 128, maxObjects: 5000, liveBytes: 8 * 1024 * 1024,
            journalEntries: 4096, journalBytes: 32 * 1024 * 1024, identityBytes: 4 * 1024 * 1024,
            historyEntries: 128, historyBytes: 8 * 1024 * 1024, inputBytes: 2 * 1024 * 1024).budget! // Trusted fixed policy; raw callers inspect failure.
    }
    func adopt(_ root: DocumentRoot, persisted: Bool, recovery: PagedPreviewSnapshot? = nil) throws {
        precondition(Thread.isMainThread && current == nil)
        let notebook = try prepareNotebook(root, recovery: recovery)
        installNotebook(notebook, root: root, persisted: persisted, recovery: recovery)
    }
    func adoptMixedMemory(_ root: DocumentRoot, ink: AppleMixedMemoryInk) throws -> PagedPreviewNotebook {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, editors.isEmpty, !transferBusy, exportDocument == nil else {
            throw CocoaError(.fileReadNoPermission)
        }
        var hasMissingArtwork = false
        root.scene.forEachSceneObject { object in
            if !(object is StrokeObject) && !ink.contains(object) { hasMissingArtwork = true }
        }
        guard !hasMissingArtwork else { throw CocoaError(.fileReadCorruptFile) }
        let notebook = try ControlledMixedToolSession.shared.open(initial: root, sessionNonce: UUID().uuidString,
            ownerCheck: { precondition(Thread.isMainThread) })
        mixedMemoryInk = ink
        installNotebook(notebook, root: root, persisted: false, recovery: nil)
        return notebook
    }
    func finishMixedMemory(_ note: PagedPreviewNotebook) -> DocumentRoot? {
        precondition(Thread.isMainThread)
        guard current === note, note.isMixedMemoryPreview, editors.isEmpty, !note.hasActiveStroke, !note.hasPendingStroke else {
            return nil
        }
        let root = note.snapshot()
        precondition(note.retire())
        retireInk(); inkView = nil
        navigationEpoch += 1; current = nil; mixedMemoryInk = nil
        return root
    }
    func drawMixedFallback(_ object: SceneObject, in context: CGContext, note: PagedPreviewNotebook) {
        guard current === note, let ink = mixedMemoryInk else { return }
        context.saveGState()
        ink.drawFallback(object, context)
        context.restoreGState()
    }
    private func prepareNotebook(_ root: DocumentRoot, recovery: PagedPreviewSnapshot?) throws -> PagedPreviewNotebook {
        let budget = previewBudget
        let checkpoint = try recovery ?? PagedPreviewSnapshot.companion.fromRoot(root: root)
        guard checkpoint.root === root else { throw CocoaError(.fileReadCorruptFile) }
        let opening = PagedPreviewNotebook.companion.openRecovery(snapshot: checkpoint, sessionNonce: UUID().uuidString, budget: budget,
            ownerCheck: { precondition(Thread.isMainThread) })
        guard let notebook = opening.notebook else { throw NotebookAdoptionFailure.error(for: opening.failure) }
        return notebook
    }
    private func installNotebook(_ notebook: PagedPreviewNotebook, root: DocumentRoot, persisted: Bool, recovery: PagedPreviewSnapshot?) {
        precondition(current == nil)
        current = notebook
        savedRoot = persisted && ledger.latest(documentId: root.id.value) == nil ? root : nil
        savedPending = savedRoot != nil ? recovery?.pending : nil
        revision = root.revision
    }
    func attachEditor(_ identity: UUID, documentId: String) -> Bool {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current?.documentId == documentId,
              editors.contains(identity) || editors.count < 8 else {
            status = "编辑窗口已满或会话已切换，请返回后重试"; return false
        }
        editors.insert(identity); return true
    }
    func hasEditor(_ identity: UUID) -> Bool { precondition(Thread.isMainThread); return editors.contains(identity) }
    func forgetEditor(_ identity: UUID) { precondition(Thread.isMainThread); editors.remove(identity) }
    func leaveEditor(_ identity: UUID, documentId: String) -> PreviewEditorDeparture {
        precondition(Thread.isMainThread)
        guard current?.documentId == documentId, editors.contains(identity) else { return .stale }
        flushReadingPositionNow()
        if editors.count > 1 {
            guard save() else { return .retryRequired }
            editors.remove(identity); return .detached
        }
        guard !transferBusy, exportDocument == nil else { status = "请先完成或取消文件操作"; return .retryRequired }
        editors.remove(identity)
        guard prepareCurrentClose(cancelInput: false) else {
            editors.insert(identity); status = "原笔记尚待保存，请保存重试后返回"; return .retryRequired
        }
        retireCurrent(); return .documentClosed
    }
    func createForEditor() -> PagedPreviewNotebook? {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, editors.isEmpty, !transferBusy, exportDocument == nil,
              prepareCurrentClose(cancelInput: false) else {
            status = "其他窗口正在编辑，或原笔记尚待保存，请完成后重试"; return nil
        }
        if current != nil { retireCurrent() }
        create(); return current
    }
    func create() {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil else { return }
        let opening = PagedPreviewNotebook.companion.createValidated(documentId: UUID().uuidString, title: "未命名笔记",
            sessionNonce: UUID().uuidString, width: 595, height: 842, paper: .blank, budget: previewBudget,
            ownerCheck: { precondition(Thread.isMainThread) })
        guard let note = opening.notebook else { status = "新建失败，已有笔记仍保留"; return }
        navigationEpoch += 1
        current = note; savedRoot = nil; savedPending = nil; revision = note.changeVersion
        let slot = ReadingPositionSlot()
        slot.status = .ready
        slot.restoreSettled = true
        positionSlots[note.documentId] = slot
        save()
    }
    private var catalogFailureStatus: String?
    private var searchErrorStatus: String?
    private func showCatalogFailure(_ message: String) {
        catalogError = true; catalogFailureStatus = message; status = message
    }
    private func showSearchFailure(_ message: String) {
        searchError = true; searchErrorStatus = message; status = message
    }
    private func clearSearchFailure() {
        if status == searchErrorStatus { status = "" }
        searchError = false; searchErrorStatus = nil
    }
    var isSearchActive: Bool {
        PreviewStore.normalizedSearchNeedle(librarySearchQuery) != nil
    }
    private func installCatalog(
        _ disk: [LocalNote],
        folders diskFolders: [LocalFolder]? = nil,
        trashedGroups: [LocalTrashedFolderGroup]? = nil,
        failure: String? = nil
    ) {
        precondition(Thread.isMainThread)
        if let diskFolders {
            folders = diskFolders
        }
        let needle = PreviewStore.normalizedSearchNeedle(librarySearchQuery)
        if let trashedGroups {
            trashedFolderGroups = needle == nil ? trashedGroups : []
        } else if needle != nil {
            trashedFolderGroups = []
        }
        var diskMetadata: [String: (folderId: String?, favorite: Bool)] = [:]
        for row in disk {
            diskMetadata[row.id] = (row.folderId, row.favorite)
            knownNoteMetadata[row.id] = (row.folderId, row.favorite)
        }
        let retainedAll = ledger.states().map { entry -> (canonicalTitle: String, note: LocalNote) in
            let id = entry.snapshot.documentId
            let meta = diskMetadata[id] ?? knownNoteMetadata[id]
            return (
                canonicalTitle: entry.snapshot.title,
                note: LocalNote(
                    id: id,
                    title: entry.snapshot.title + "（未保存）",
                    date: Date(),
                    trashed: false,
                    version: nil,
                    deletedAt: nil,
                    folderId: meta?.folderId,
                    favorite: meta?.favorite ?? false
                )
            )
        }
        // Always suppress stale disk rows for any document currently held in the unsaved ledger,
        // even when its updated unsaved title no longer matches the active search query.
        let retainedIds = Set(retainedAll.map { $0.note.id })
        let retained = retainedAll.compactMap { pair -> LocalNote? in
            let note = pair.note
            if libraryFavoritesOnly && !note.favorite { return nil }
            switch libraryFolderFilter {
            case .any: break
            case .rootOnly: if note.folderId != nil { return nil }
            case .inFolder(let target): if note.folderId != target { return nil }
            }
            // Match search against canonical document title, never the "（未保存）" display suffix.
            guard PreviewStore.matchesTitleQuery(pair.canonicalTitle, needle: needle) else { return nil }
            return note
        }
        var rows = retained.count
        var text = retained.reduce(Int64(0)) { $0 + Int64($1.id.utf16.count + $1.title.utf16.count) }
        var valid = retained.allSatisfy { (1...128).contains($0.id.utf16.count) && $0.title.utf16.count <= 125 }
        let filteredDiskActive = disk.filter {
            !$0.trashed && !retainedIds.contains($0.id) &&
                (failure != nil || PreviewStore.matchesTitleQuery($0.title, needle: needle))
        }
        let filteredDiskTrashed = (failure != nil || needle == nil) ? disk.filter { $0.trashed } : []
        for row in filteredDiskActive + filteredDiskTrashed {
            rows += 1; text += Int64(row.id.utf16.count + row.title.utf16.count)
            valid = valid && (1...128).contains(row.id.utf16.count) && row.title.utf16.count <= 125
        }
        guard valid, rows <= Int(PreviewCatalogBudget.shared.maxOwnerRows),
              PreviewCatalogBudget.shared.resultByteCharge(rows: Int32(rows), textCodeUnits: text) <= catalogResultByteLimit else {
            showCatalogFailure("列表超过预览元数据容量，原列表与文件仍保留"); return
        }
        let sortedActive = PreviewStore.sortNotes(filteredDiskActive + retained, trashed: false, sort: librarySort)
        let sortedTrashed = PreviewStore.sortNotes(filteredDiskTrashed, trashed: true, sort: librarySort)
        notes = sortedActive + sortedTrashed
        if let failure { showCatalogFailure(failure) }
        else {
            if status == catalogFailureStatus { status = "" }
            catalogError = false; catalogFailureStatus = nil
            clearSearchFailure()
        }
    }

    func setLibrarySearchQuery(_ query: String) {
        precondition(Thread.isMainThread)
        let changed = librarySearchQuery != query
        if !PreviewStore.isValidSearchQuery(query) {
            librarySearchQuery = query
            libraryFilterEpoch += 1
            notes = []
            trashedFolderGroups = []
            catalogError = false; catalogFailureStatus = nil
            showSearchFailure(PreviewStore.invalidSearchQueryMessage)
            return
        }
        let wasError = searchError || catalogError
        librarySearchQuery = query
        if changed || wasError {
            clearSearchFailure()
            libraryFilterEpoch += 1
            refresh()
        }
    }

    func clearLibrarySearch() {
        precondition(Thread.isMainThread)
        setLibrarySearchQuery("")
    }

    func setLibraryFolderFilter(_ filter: LibraryFolderFilter) {
        precondition(Thread.isMainThread)
        guard libraryFolderFilter != filter else { return }
        libraryFolderFilter = filter
        libraryFilterEpoch += 1
        refresh()
    }

    func setLibraryFavoritesOnly(_ enabled: Bool) {
        precondition(Thread.isMainThread)
        guard libraryFavoritesOnly != enabled else { return }
        libraryFavoritesOnly = enabled
        libraryFilterEpoch += 1
        refresh()
    }

    func setLibrarySort(_ sort: LibrarySortOrder) {
        precondition(Thread.isMainThread)
        guard librarySort != sort else { return }
        librarySort = sort
        libraryFilterEpoch += 1
        refresh()
    }

    func setLibraryViewMode(_ mode: LibraryViewMode) {
        precondition(Thread.isMainThread)
        guard libraryViewMode != mode else { return }
        libraryViewMode = mode
        viewModeStore.save(mode)
    }

    func toggleLibraryViewMode() {
        setLibraryViewMode(libraryViewMode == .list ? .grid : .list)
    }

    func resetLibraryFilters() {
        precondition(Thread.isMainThread)
        let changed = libraryFolderFilter != .any || libraryFavoritesOnly
        libraryFolderFilter = .any
        libraryFavoritesOnly = false
        if changed {
            libraryFilterEpoch += 1
            refresh()
        }
    }

    func resetLibraryFiltersAndSearch() {
        precondition(Thread.isMainThread)
        let changed = libraryFolderFilter != .any || libraryFavoritesOnly || !librarySearchQuery.isEmpty || searchError
        libraryFolderFilter = .any
        libraryFavoritesOnly = false
        librarySearchQuery = ""
        clearSearchFailure()
        if changed {
            libraryFilterEpoch += 1
            refresh()
        }
    }

    var currentFolder: LocalFolder? {
        guard case .inFolder(let id) = libraryFolderFilter else { return nil }
        return folders.first(where: { $0.id == id })
    }

    func childFolders(of parentId: String?) -> [LocalFolder] {
        folders.filter { $0.parentId == parentId }
    }

    func folderName(for folderId: String?) -> String? {
        guard let folderId else { return nil }
        return folders.first(where: { $0.id == folderId })?.name
    }

    func folderPath(for folderId: String) -> String {
        let byId = Dictionary(uniqueKeysWithValues: folders.map { ($0.id, $0) })
        var parts: [String] = []
        var visited = Set<String>()
        var cursor: String? = folderId
        while let id = cursor, !visited.contains(id), let folder = byId[id] {
            visited.insert(id)
            parts.append(folder.name)
            cursor = folder.parentId
        }
        return parts.reversed().joined(separator: " / ")
    }

    func moveTargetsForFolder(_ folderId: String) -> [LocalFolder] {
        var childrenByParent: [String?: [LocalFolder]] = [:]
        for folder in folders {
            childrenByParent[folder.parentId, default: []].append(folder)
        }
        var excluded: Set<String> = [folderId]
        var queue = [folderId]
        var head = 0
        while head < queue.count {
            let id = queue[head]
            head += 1
            for child in childrenByParent[id] ?? [] where !excluded.contains(child.id) {
                excluded.insert(child.id)
                queue.append(child.id)
            }
        }
        return folders.filter { !excluded.contains($0.id) }
    }

    var matchingSearchFolders: [LocalFolder] {
        guard !searchError, !libraryFavoritesOnly,
              let needle = PreviewStore.normalizedSearchNeedle(librarySearchQuery) else {
            return []
        }
        let candidates: [LocalFolder]
        switch libraryFolderFilter {
        case .any:
            candidates = folders
        case .rootOnly:
            return []
        case .inFolder(let activeId):
            let childrenByParent = Dictionary(grouping: folders, by: \.parentId)
            var descendants: [LocalFolder] = []
            var visited: Set<String> = [activeId]
            var queue = [activeId]
            var head = 0
            while head < queue.count {
                let id = queue[head]; head += 1
                for child in childrenByParent[id] ?? [] where visited.insert(child.id).inserted {
                    descendants.append(child)
                    queue.append(child.id)
                }
            }
            candidates = descendants
        }
        return candidates
            .filter { $0.deletedAt == nil && PreviewStore.matchesTitleQuery($0.name, needle: needle) }
            .sorted { lhs, rhs in
                if lhs.name != rhs.name { return lhs.name < rhs.name }
                return lhs.id < rhs.id
            }
    }

    @discardableResult
    func openSearchFolderHit(_ folderId: String) -> Bool {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, folders.contains(where: { $0.id == folderId && $0.deletedAt == nil }) else {
            status = "目标目录已变化，已刷新列表"
            refresh()
            return false
        }
        libraryFolderFilter = .inFolder(folderId)
        libraryFavoritesOnly = false
        librarySearchQuery = ""
        clearSearchFailure()
        libraryFilterEpoch += 1
        refresh()
        return true
    }

    var emptyLibraryMessage: String {
        if searchError { return "搜索词无效或过长，请缩短至 120 个字符以内。" }
        if catalogError { return "暂时无法读取笔记，请稍后重试。" }
        if isSearchActive {
            let folderCount = matchingSearchFolders.count
            return folderCount > 0 ? "没有匹配标题的笔记（已命中 \(folderCount) 个目录）。" : "没有匹配标题的笔记。"
        }
        if libraryFavoritesOnly { return "当前范围内没有收藏的笔记。" }
        switch libraryFolderFilter {
        case .inFolder: return "此目录暂无笔记。"
        case .rootOnly: return "没有未归档的笔记。"
        case .any: return "还没有笔记，写下第一个想法。"
        }
    }

    func createFolder(
        name: String,
        parentId: String? = nil,
        id: String = UUID().uuidString,
        completion: ((LocalFolderMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf16.count <= PreviewStore.maxFolderNameLength else {
            status = LocalLibraryOrgFailure.invalidName.message
            completion?(.rejected(.invalidName))
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, id, trimmed, parentId), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderMutationResult in
            try PreviewStore(input.0).createFolder(id: input.1, name: input.2, parentId: input.3)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .committed(let folder):
                    self.status = "已创建目录「\(folder.name)」"
                    self.refresh()
                case .deleted:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "创建目录结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func renameFolder(
        id: String,
        name: String,
        completion: ((LocalFolderMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf16.count <= PreviewStore.maxFolderNameLength else {
            status = LocalLibraryOrgFailure.invalidName.message
            completion?(.rejected(.invalidName))
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, id, trimmed), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderMutationResult in
            try PreviewStore(input.0).renameFolder(id: input.1, name: input.2)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .committed(let folder):
                    self.status = "目录已重命名为「\(folder.name)」"
                    self.refresh()
                case .deleted:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "重命名目录结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func moveFolder(
        id: String,
        parentId: String?,
        completion: ((LocalFolderMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, id, parentId), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderMutationResult in
            try PreviewStore(input.0).moveFolder(id: input.1, parentId: input.2)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .committed(let folder):
                    self.status = "已移动目录「\(folder.name)」"
                    self.refresh()
                case .deleted:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "移动目录结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func deleteEmptyFolder(
        id: String,
        completion: ((LocalFolderMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        let parentBeforeDelete = folders.first(where: { $0.id == id })?.parentId
        transferBusy = true
        request(input: (directory, id), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderMutationResult in
            try PreviewStore(input.0).deleteEmptyFolder(id: input.1)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .deleted(let deletedId):
                    if self.libraryFolderFilter == .inFolder(deletedId) {
                        self.libraryFolderFilter = parentBeforeDelete.map(LibraryFolderFilter.inFolder) ?? .any
                        self.libraryFilterEpoch += 1
                    }
                    self.status = "已删除空目录"
                    self.refresh()
                case .committed:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "删除目录结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func moveDocumentToFolder(
        noteId: String,
        folderId: String?,
        completion: ((LocalDocumentMetadataMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, noteId, folderId), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalDocumentMetadataMutationResult in
            try PreviewStore(input.0).moveDocumentToFolder(id: input.1, folderId: input.2)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .committed(let updated):
                    self.knownNoteMetadata[updated.id] = (updated.folderId, updated.favorite)
                    self.status = folderId == nil ? "已移动到根目录（未归档）" : "已移动到目录"
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "移动笔记结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func setFavorite(
        noteId: String,
        favorite: Bool,
        completion: ((LocalDocumentMetadataMutationResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, noteId, favorite), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalDocumentMetadataMutationResult in
            try PreviewStore(input.0).setFavorite(id: input.1, favorite: input.2)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let mutation):
                switch mutation {
                case .committed(let updated):
                    self.knownNoteMetadata[updated.id] = (updated.folderId, updated.favorite)
                    self.status = favorite ? "已收藏笔记" : "已取消收藏"
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(mutation)
            case .outcomeUnknown:
                self.status = "收藏更新结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func trashFolderTree(
        id: String,
        completion: ((LocalFolderTreeTrashResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy, ledger.states().isEmpty else {
            status = "请先保存并关闭全部笔记，再将目录移入回收站"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        let parentBeforeTrash = folders.first(where: { $0.id == id })?.parentId
        transferBusy = true
        request(input: (directory, id), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderTreeTrashResult in
            try PreviewStore(input.0).trashFolderTree(id: input.1)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let outcome):
                switch outcome {
                case .trashed(let group):
                    let trashedIds = Set(group.folders.map(\.id))
                    if case .inFolder(let activeId) = self.libraryFolderFilter, trashedIds.contains(activeId) {
                        self.libraryFolderFilter = parentBeforeTrash.map(LibraryFolderFilter.inFolder) ?? .any
                        self.libraryFilterEpoch += 1
                    }
                    self.status = "已将目录「\(group.rootFolder.name)」移入回收站"
                    self.refresh()
                case .restored:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(outcome)
            case .outcomeUnknown:
                self.status = "目录移入回收站结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func restoreFolderTree(
        rootFolderId: String,
        completion: ((LocalFolderTreeTrashResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy else {
            status = "请先完成当前操作并关闭笔记"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, rootFolderId), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalFolderTreeTrashResult in
            try PreviewStore(input.0).restoreFolderTree(rootFolderId: input.1)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let outcome):
                switch outcome {
                case .restored(let rootFolder, _, _, let fellBack):
                    let suffix = fellBack ? "（原上级已不在，已恢复到根目录）" : ""
                    self.status = "已整体恢复目录「\(rootFolder.name)」\(suffix)"
                    self.refresh()
                case .trashed:
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                }
                completion?(outcome)
            case .outcomeUnknown:
                self.status = "目录恢复结果暂无法确认，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func inspectTrashPurge(
        completion: ((LocalTrashPurgeSnapshot?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, !transferBusy else {
            status = "请先完成当前操作后再查看清空范围"
            completion?(nil)
            return
        }
        let epoch = navigationEpoch
        transferBusy = true
        request(input: directory, bytes: Self.libraryOrgWorkBytes, compute: { dir -> LocalTrashPurgeSnapshot in
            try PreviewStore(dir).inspectTrashPurge()
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，无法统计回收站影响范围，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let snapshot):
                if snapshot.isEmpty {
                    self.status = "回收站是空的，无需清空"
                    completion?(nil)
                } else {
                    completion?(snapshot)
                }
            case .outcomeUnknown:
                self.status = "统计回收站影响范围失败，原资料库未改动"
                completion?(nil)
            }
        }
    }

    func purgeTrash(
        expectedSnapshotToken: String,
        completion: ((LocalTrashPurgeResult?) -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, current == nil, !transferBusy, ledger.states().isEmpty else {
            status = "请先保存并关闭全部笔记，再清空回收站"
            completion?(nil)
            return
        }
        navigationEpoch += 1
        let epoch = navigationEpoch
        transferBusy = true
        request(input: (directory, expectedSnapshotToken), bytes: Self.libraryOrgWorkBytes, compute: { input -> LocalTrashPurgeResult in
            try PreviewStore(input.0).purgeTrash(expectedSnapshotToken: input.1)
        }, rejected: {
            self.transferBusy = false
            self.status = "后台队列繁忙，回收站未清空，请重试"
            completion?(nil)
        }) { result in
            self.transferBusy = false
            guard self.navigationEpoch == epoch else { completion?(nil); return }
            switch result {
            case .succeeded(let outcome):
                switch outcome {
                case .purged(_, let folderIds, let docIds, _, _, _):
                    self.status = "已清空回收站：\(folderIds.count) 个目录、\(docIds.count) 份文档"
                    self.refresh()
                case .rejected(let reason):
                    self.status = reason.message
                    self.refresh()
                }
                completion?(outcome)
            case .outcomeUnknown:
                self.status = "无法确认回收站清空是否已提交，请刷新列表核对"
                self.refresh()
                completion?(nil)
            }
        }
    }

    func trashPurgeImpactMessage(for snapshot: LocalTrashPurgeSnapshot) -> String {
        var lines: [String] = ["将永久删除以下回收站内容："]
        var folderLine = "• 文件夹：\(snapshot.folderCount) 个（\(snapshot.folderGroupCount) 个回收目录组"
        if snapshot.emptyFolderGroupCount > 0 {
            folderLine += "，含 \(snapshot.emptyFolderGroupCount) 个空目录组"
        }
        folderLine += "）"
        lines.append(folderLine)
        lines.append("• 笔记与文档：\(snapshot.documentCount) 份（手写笔记 \(snapshot.pagedNoteCount) 份、PDF \(snapshot.pdfDocumentCount) 份）")
        if !snapshot.folderGroups.isEmpty {
            let names = snapshot.folderGroups.prefix(5).map(\.rootFolder.name).joined(separator: "、")
            let suffix = snapshot.folderGroups.count > 5 ? " 等共 \(snapshot.folderGroups.count) 组" : ""
            lines.append("• 涉及目录组：\(names)\(suffix)")
        }
        if !snapshot.trashedDocuments.isEmpty {
            let titles = snapshot.trashedDocuments.prefix(5).map(\.title).joined(separator: "、")
            let suffix = snapshot.trashedDocuments.count > 5 ? " 等共 \(snapshot.trashedDocuments.count) 份" : ""
            lines.append("• 涉及文档：\(titles)\(suffix)")
        }
        lines.append("")
        lines.append("永久清空后无法从回收站恢复；历史备份与底层资源仍受安全回收策略保护。")
        return lines.joined(separator: "\n")
    }

    func changeLibrary(_ action: PreviewStore.Action, _ note: LocalNote) {
        guard !ownerRetiring, current == nil, !transferBusy, ledger.latest(documentId: note.id) == nil else {
            status = "请先完成保存并关闭笔记"; return
        }
        navigationEpoch += 1
        transferBusy = true
        request(input: (directory, action, note), bytes: PagedPreviewCodec.shared.maximumDecodingWorkByteCharge(), compute: { input -> String? in
            do {
                try PreviewStore(input.0).perform(input.1, note: input.2)
                return nil
            } catch LocalTrashActionFailure.groupedNote {
                return LocalLibraryOrgFailure.groupedNote.message
            }
        }, rejected: { transferBusy = false; status = "后台队列繁忙，请重试" }) { result in
            self.transferBusy = false
            switch result {
            case .succeeded(let refusal):
                self.status = refusal ?? "笔记列表已更新"
            case .outcomeUnknown:
                self.status = "操作未确认，请刷新列表并检查备份"
            }
            self.refresh()
        }
    }
    func refresh() {
        guard !ownerRetiring else { return }
        guard PreviewStore.isValidSearchQuery(librarySearchQuery) else {
            libraryFilterEpoch += 1
            notes = []
            catalogError = false; catalogFailureStatus = nil
            showSearchFailure(PreviewStore.invalidSearchQueryMessage)
            return
        }
        let pathUnits = directory.path.utf16.count
        let queryUnits = librarySearchQuery.utf16.count
        guard pathUnits <= Int32.max else { showCatalogFailure("列表路径超过预览容量，原列表仍保留"); return }
        let filterSnapshot = libraryFolderFilter
        let favoritesSnapshot = libraryFavoritesOnly
        let sortSnapshot = librarySort
        let querySnapshot = librarySearchQuery
        let capturedFilterEpoch = libraryFilterEpoch
        let workBytes = PreviewCatalogBudget.shared.workByteCharge(directoryPathCodeUnits: Int32(pathUnits)) + Int64(queryUnits * 2)
        request(input: (directory, filterSnapshot, favoritesSnapshot, sortSnapshot, querySnapshot), bytes: workBytes, compute: { input -> PreparedCatalog in
            do {
                let root = input.0
                // Opening an empty library for a memory-only session must not create a database.
                try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
                var failure: Error?
                guard let entries = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil,
                    options: [.skipsSubdirectoryDescendants], errorHandler: { _, error in failure = error; return false })
                else { throw CocoaError(.fileReadUnknown) }
                if entries.nextObject() == nil {
                    if let failure { throw failure }
                    return .complete([], [], [])
                }
                let store = try PreviewStore(root)
                let diskNotes = try store.catalog(folderFilter: input.1, favoritesOnly: input.2, sort: input.3, query: input.4)
                let diskFolders = try store.listFolders()
                let diskTrashedGroups = try store.listTrashedFolderGroups()
                return .complete(diskNotes, diskFolders, diskTrashedGroups)
            }
            catch is CatalogCapacityRefusal { return .capacity }
            catch is CatalogQueryRefusal { return .invalidQuery }
        }, rejected: { installCatalog(notes, failure: "后台队列繁忙，请重试读取笔记") }) { result in
            guard self.libraryFilterEpoch == capturedFilterEpoch else { return }
            switch result {
            case .succeeded(let prepared):
                switch prepared {
                case .complete(let disk, let diskFolders, let diskTrashedGroups):
                    if case .inFolder(let folderId) = self.libraryFolderFilter,
                       !diskFolders.contains(where: { $0.id == folderId }) {
                        self.folders = diskFolders
                        self.trashedFolderGroups = self.isSearchActive ? [] : diskTrashedGroups
                        self.libraryFolderFilter = .any
                        self.libraryFilterEpoch += 1
                        DispatchQueue.main.async { [weak self] in self?.refresh() }
                        return
                    }
                    self.installCatalog(disk, folders: diskFolders, trashedGroups: diskTrashedGroups)
                case .capacity: self.installCatalog(self.notes, failure: "列表超过预览记录容量，原列表与文件仍保留")
                case .invalidQuery:
                    self.notes = []
                    self.trashedFolderGroups = []
                    self.catalogError = false; self.catalogFailureStatus = nil
                    self.showSearchFailure(PreviewStore.invalidSearchQueryMessage)
                }
            case .outcomeUnknown: self.installCatalog(self.notes, failure: "列表读取失败，原文件与未保存内容仍保留")
            }
        }
    }
    func open(_ id: String) {
        openDocument(id, replacingIdle: false, isRequested: { true }, opened: nil)
    }
    func openForEditor(_ id: String, isRequested: @escaping () -> Bool = { true },
                       opened: @escaping (PagedPreviewNotebook) -> Void) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, isRequested() else { return }
        if let note = current, note.documentId == id { opened(note); return }
        guard editors.isEmpty, !transferBusy, exportDocument == nil else {
            status = "其他窗口正在编辑或有文件操作，请完成后重试"; return
        }
        openDocument(id, replacingIdle: true, isRequested: isRequested, opened: opened)
    }
    private func openDocument(_ id: String, replacingIdle: Bool, isRequested: @escaping () -> Bool,
                              opened: ((PagedPreviewNotebook) -> Void)?) {
        guard !ownerRetiring, isRequested(), current == nil || (replacingIdle && editors.isEmpty) else { return }
        guard PreviewFileIO.isLocalDocumentId(id) else { status = LocalReadFailure.invalidLocalIdentity.message; return }
        let previous = current
        navigationEpoch += 1
        let navigation = navigationEpoch
        let retained = ledger.latest(documentId: id)
        let workBytes = ApplePreviewEditorAdmission.shared.openWorkByteCharge(retained: retained)
        status = "正在打开…"
        request(input: (Self.file(id, directory: directory), id, retained, beforeOpenRead), bytes: workBytes, compute: { input -> OpenedDocumentPayload in
            let rootDir = input.0.deletingLastPathComponent()
            if let retained = input.2 as? PagedPreviewSnapshot {
                let reading = PreviewFileIO.acceptRecovery(retained, documentId: input.1)
                let dbURL = rootDir.appendingPathComponent(UnifiedStorageSchemaV1.databaseFileName)
                let position: ReadingPositionIoRead?
                if case .opened = reading, FileManager.default.fileExists(atPath: dbURL.path) {
                    do {
                        position = .result(try PreviewStore(rootDir).loadReadingPosition(input.1))
                    } catch {
                        position = .failed
                    }
                } else {
                    position = nil
                }
                return OpenedDocumentPayload(reading: reading, position: position)
            }
            guard input.2 == nil else { throw CocoaError(.fileReadCorruptFile) }
            do {
                try input.3()
                let store = try PreviewStore(rootDir)
                let reading = try store.open(input.1)
                let position: ReadingPositionIoRead?
                if case .opened = reading {
                    do {
                        position = .result(try store.loadReadingPosition(input.1))
                    } catch {
                        position = .failed
                    }
                } else {
                    position = nil
                }
                return OpenedDocumentPayload(reading: reading, position: position)
            } catch let error as NSError where error.domain == NSCocoaErrorDomain || error.domain == NSPOSIXErrorDomain {
                return OpenedDocumentPayload(reading: .refused(.ioFailure), position: nil)
            }
        }, rejected: { status = "后台队列繁忙，请重新打开笔记" }) { result in
            guard self.navigationEpoch == navigation, self.current === previous, isRequested() else { return }
            let latest = self.ledger.latest(documentId: id)
            // A later same-note write cannot ACK ahead of this read on the serial worker.
            if let latest, latest !== retained {
                // Retry the pure read after ACK; no old notebook payload is placed on a callback queue.
                DispatchQueue.main.async { [weak self, weak previous] in
                    guard let self, self.navigationEpoch == navigation, self.current === previous else { return }
                    self.openDocument(id, replacingIdle: replacingIdle, isRequested: isRequested, opened: opened)
                }
                return
            }
            switch result {
            case .succeeded(let payload):
                let captured: PagedPreviewSnapshot
                switch payload.reading {
                case .opened(let snapshot): captured = snapshot
                case .refused(let failure): self.status = failure.message; return
                }
                guard self.editors.isEmpty, (!replacingIdle || (!self.transferBusy && self.exportDocument == nil)),
                      self.current?.hasActiveStroke != true else {
                    self.status = "其他窗口正在编辑，或原笔记尚待保存，请完成后重试"; return
                }
                // A preceding write may ACK this exact retained snapshot before delivery.
                let persisted = latest == nil
                do {
                    // Saving can commit the current pending stroke. Check target admission before that side effect.
                    if self.current != nil,
                       let failure = ApplePreviewEditorAdmission.shared.failure(snapshot: captured, budget: self.previewBudget) {
                        throw NotebookAdoptionFailure.error(for: failure)
                    }
                    guard self.prepareCurrentClose(cancelInput: false) else {
                        self.status = "其他窗口正在编辑，或原笔记尚待保存，请完成后重试"; return
                    }
                    let notebook = try self.prepareNotebook(captured.root, recovery: captured)
                    if self.current != nil { self.retireCurrent() }
                    self.installNotebook(notebook, root: captured.root, persisted: persisted, recovery: captured)
                    if let position = payload.position {
                        self.applyReadingPositionRead(id, read: position)
                    }
                }
                catch let failure as NotebookAdoptionFailure { self.status = failure.message; return }
                catch { self.status = "打开失败，原文件仍保留"; return }
                let note = self.current!
                self.status = note.hasPendingStroke ? "已恢复未提交笔迹，请点击保存重试提交" : (persisted ? "已打开 · \(note.totalStrokeCount) 笔" : "有更改尚未保存，请重试保存")
                opened?(note)
            case .outcomeUnknown: self.status = "读取结果暂无法确认，请稍后重试"
            }
        }
    }
    func changed() { revision = current?.changeVersion ?? 0; save() }
    @discardableResult
    func insertImageData(
        _ data: Data,
        targetNote: PagedPreviewNotebook,
        topLeft: CGPoint = CGPoint(x: 40, y: 40),
        maxDisplayWidth: Double = 280.0
    ) -> Result<(id: String, meta: ImageResourceStore.StoredMeta), Error> {
        precondition(Thread.isMainThread)
        guard current === targetNote else {
            let err = ImageResourceError.readFailed("当前笔记已切换，未插入图片")
            status = err.localizedDescription
            return .failure(err)
        }
        guard !targetNote.isReadOnly else {
            let err = ImageResourceError.readFailed("阅读模式不能插入图片")
            status = err.localizedDescription
            return .failure(err)
        }
        if targetNote.hasActiveStroke {
            targetNote.cancelStroke()
        }
        guard !targetNote.hasActiveStroke else {
            let err = ImageResourceError.readFailed("请先完成当前笔画再插入图片")
            status = err.localizedDescription
            return .failure(err)
        }
        let receipt: ImageResourceStore.ImportReceipt
        do {
            receipt = try imageStore.importDataWithReceipt(data)
        } catch {
            status = error.localizedDescription
            return .failure(error)
        }
        let meta = receipt.meta
        let insertedId = ImageOrderSessionFacade.shared.insertImage(
            notebook: targetNote,
            sha256: meta.sha256,
            byteCount: Int64(meta.byteCount),
            format: meta.format == .png ? .png : .jpeg,
            pixelWidth: Int32(meta.pixelWidth),
            pixelHeight: Int32(meta.pixelHeight),
            exifOrientation: Int32(meta.exifOrientation),
            topLeftX: Double(topLeft.x),
            topLeftY: Double(topLeft.y),
            maxDisplayWidth: maxDisplayWidth
        )
        guard let insertedId else {
            if receipt.createdNewResource {
                imageStore.removeUnreferencedNewResource(sha256: meta.sha256)
            }
            let msg = previewFailureMessage(targetNote.lastFailure)
            status = msg
            return .failure(ImageResourceError.readFailed(msg))
        }
        changed()
        return .success((id: insertedId, meta: meta))
    }
    @discardableResult
    func insertImage(
        from url: URL,
        targetNote: PagedPreviewNotebook,
        topLeft: CGPoint = CGPoint(x: 40, y: 40),
        maxDisplayWidth: Double = 280.0
    ) -> Result<(id: String, meta: ImageResourceStore.StoredMeta), Error> {
        precondition(Thread.isMainThread)
        do {
            let data = try ImageResourceStore.readBoundedData(from: url, maxBytes: imageStore.maxBytes)
            return insertImageData(data, targetNote: targetNote, topLeft: topLeft, maxDisplayWidth: maxDisplayWidth)
        } catch {
            status = error.localizedDescription
            return .failure(error)
        }
    }
    func prepareExport(editor: UUID? = nil) {
        guard !ownerRetiring, !transferBusy, exportDocument == nil, let note = current, !note.isMixedMemoryPreview else { return }
        if let editor {
            guard editors.contains(editor), !note.hasActiveStroke else {
                status = "其他窗口正在输入，请完成后再导出"; return
            }
        }
        note.cancelStroke()
        guard note.retryPendingStroke() else { status = previewFailureMessage(note.lastFailure); return }
        let ticket = UUID()
        exportEditor = editor; exportRequest = ticket
        transferBusy = true; status = "正在准备备份…"
        let snapshot = note.capture(), resultLimit = exportResultByteLimit
        let navigation = navigationEpoch
        request(input: snapshot, bytes: snapshot.encodingWorkByteCharge, compute: { captured -> PreparedExport in
            let encoded = try captured.encode()
            // Count UTF8 without constructing Data; the owner keeps this result after worker ACK.
            guard encoded.utf16.count <= Int(PagedPreviewCodec.shared.maximumCharacterCount()), resultLimit >= 512,
                  encoded.utf8.count <= PreviewFileIO.maxReadBytes,
                  encoded.utf8.count <= resultLimit - 512 else { return .capacity }
            return .ready(PreviewBackup(data: Data(encoded.utf8)))
        }, rejected: { transferBusy = false; exportEditor = nil; exportRequest = nil; status = "后台队列繁忙，请重新导出" }) { result in
            self.transferBusy = false
            guard self.exportRequest == ticket else { return }
            guard self.navigationEpoch == navigation else {
                self.exportEditor = nil; self.exportRequest = nil; return
            }
            switch result {
            case .succeeded(let prepared):
                switch prepared {
                case .ready(let document): self.exportDocument = document
                case .capacity: self.exportEditor = nil; self.exportRequest = nil; self.status = "备份超过预览导出容量，原笔记仍保留"
                }
            case .outcomeUnknown: self.exportEditor = nil; self.exportRequest = nil; self.status = "备份生成失败，笔记仍保留，请重试"
            }
        }
    }
    func importCopy(_ url: URL, isRequested: @escaping () -> Bool = { true },
                    opened: ((PagedPreviewNotebook) -> Void)? = nil) {
        guard !ownerRetiring, !transferBusy, exportDocument == nil else { return }
        transferBusy = true; status = "正在校验并导入…"
        let scoped = url.startAccessingSecurityScopedResource()
        let id = UUID().uuidString, navigation = navigationEpoch
        request(input: (url, scoped, Self.file(id, directory: directory), id), bytes: PagedPreviewCodec.shared.maximumDecodingWorkByteCharge(), compute: { input -> Result<DocumentRoot, LocalReadFailure> in
            defer { if input.1 { input.0.stopAccessingSecurityScopedResource() } }
            let source: DocumentRoot
            switch try PreviewFileIO.readImport(input.0) {
            case .success(let root): source = root
            case .failure(let reason): return .failure(reason)
            }
            let pages = Dictionary(uniqueKeysWithValues: source.pages().map { ($0.id, PageId(value: UUID().uuidString)) })
            let layers = Dictionary(uniqueKeysWithValues: source.pages().map { ($0.layerId, LayerId(value: UUID().uuidString)) })
            let objects = Dictionary(uniqueKeysWithValues: source.scene.objects().map { ($0.id, ObjectId(value: UUID().uuidString)) })
            let root = try PagedPreviewCodec.shared.doCopyAsNew(source: source, documentId: SceneId(value: input.3),
                pageIds: pages, layerIds: layers, objectIds: objects)
            guard !FileManager.default.fileExists(atPath: input.2.path) else { throw CocoaError(.fileWriteFileExists) }
            let snapshot = try PagedPreviewSnapshot.companion.fromRoot(root: root)
            try PreviewStore(input.2.deletingLastPathComponent()).save(input.3, title: snapshot.title,
                body: Data(try snapshot.encode().utf8), importing: true)
            return .success(root)
        }, rejected: {
            if scoped { url.stopAccessingSecurityScopedResource() }
            transferBusy = false; status = "后台队列繁忙，请重新导入"
        }) { result in
            self.transferBusy = false
            switch result {
            case .succeeded(.success(let root)):
                // An accepted import saves the copy even after its window leaves.
                if self.current == nil, self.navigationEpoch == navigation, isRequested() {
                    self.navigationEpoch += 1
                    do { try self.adopt(root, persisted: true) }
                    catch { self.status = "副本已保存在本机，暂时无法打开，请返回列表重试"; return }
                    let note = self.current!
                    self.status = "已导入为新笔记 · \(note.totalStrokeCount) 笔"
                    opened?(note)
                } else { self.status = "备份已导入为新笔记，可返回列表查看" }
                self.refresh()
            case .succeeded(.failure(let reason)): self.status = "导入失败：\(reason.message)"
            case .outcomeUnknown: self.status = "导入结果暂无法确认，请先返回列表查看"
            }
        }
    }
    @discardableResult func save() -> Bool {
        guard let note = current else { return true }
        _ = note.retryPendingStroke()
        revision = note.changeVersion
        if note.isMixedMemoryPreview { return !note.hasPendingStroke }
        let snapshot = note.captureRecovery(), previous = ledger.latest(documentId: note.documentId)
        if savedRoot === snapshot.root && savedPending === snapshot.pending && previous == nil {
            status = note.hasPendingStroke ? "未提交笔迹已保存为恢复记录，请重试提交" : "已保存到本机 · \(note.totalStrokeCount) 笔"; return true
        }
        let admission = ledger.offer(snapshot: snapshot)
        guard admission == .accepted else {
            status = admission == .versionConflict ? "保存内容发生冲突，请保留当前笔记并导出备份" : "保存队列已满或内容版本过期，请保留当前笔记并重试"; return false
        }
        status = "正在保存… · \(note.totalStrokeCount) 笔"
        pumpWrites(); return true
    }
    private func pumpWrites() {
        while true {
            let worker = try! executor.status()
            let dispatch = ledger.admitNextWrite(availableWorkBytes: worker.availableBytes,
                maximumWorkBytes: storageWorkBytes, backendAccepting: worker.accepting)
            guard let attempt = dispatch.attempt else {
                if dispatch.disposition != .idle && dispatch.disposition != .backpressure {
                    status = dispatch.disposition == .workCapacity
                        ? "保存任务超出后台容量，更改仍保留，请保留当前笔记"
                        : "保存后端暂不可用，更改仍保留，请重试"
                }
                return
            }
            let admission = try! executor.submit(input: (attempt, Self.file(attempt.snapshot.documentId, directory: directory), observeWriteBoundary),
                chargedBytes: attempt.snapshot.encodingWorkByteCharge, compute: { input in
                    let snapshot = input.0.snapshot
                    input.2(.beforeEncoding)
                    let encoded = try snapshot.encode()
                    input.2(.afterEncoding)
                    let body = Data(encoded.utf8)
                    input.2(.beforeAtomicWrite)
                    try PreviewStore(input.1.deletingLastPathComponent()).save(snapshot.documentId, title: snapshot.title, body: body)
                    input.2(.afterAtomicWrite)
                    return true
                }, receive: { input, result in
                    let success: Bool
                    if case .succeeded = result { success = true } else { success = false }
                    precondition(self.ledger.complete(attempt: input.0, success: success))
                    let snapshot = input.0.snapshot
                    if success, let current = self.current, !current.isMixedMemoryPreview, current.documentId == snapshot.documentId {
                        self.savedRoot = (snapshot as? PagedPreviewSnapshot)?.root
                        self.savedPending = (snapshot as? PagedPreviewSnapshot)?.pending
                    }
                    if let current = self.current, !current.isMixedMemoryPreview, current.documentId == snapshot.documentId,
                       snapshot.sameContent(other: current.captureRecovery()) {
                        self.status = success ? (current.hasPendingStroke ? "未提交笔迹已保存为恢复记录，请重试提交" : "已保存到本机 · \(current.totalStrokeCount) 笔")
                            : "保存失败，更改仍保留在本机会话，请重试"
                    } else if self.current == nil && !success { self.status = "保存失败，更改仍保留，可从列表重新打开并重试" }
                    return .acknowledged // Failure is in the owner ledger before releasing worker responsibility.
                })
            if case .rejected(let reason) = admission {
                precondition(ledger.returnUnstarted(attempt: attempt))
                if reason == .stopped { status = "保存后端暂不可用，更改仍保留，请重试" }
                return
            }
        }
    }
    func close() {
        precondition(Thread.isMainThread)
        guard editors.isEmpty else { status = "其他窗口仍在编辑，请先退出各编辑窗口"; return }
        guard prepareCurrentClose(cancelInput: true) else { return }
        if current != nil { retireCurrent() }
    }
    private func prepareCurrentClose(cancelInput: Bool) -> Bool {
        guard let note = current else { return true }
        if cancelInput { note.cancelStroke() }
        guard !note.isMixedMemoryPreview, !note.hasActiveStroke, save() else { return false }
        if note.hasPendingStroke {
            guard savedRoot === note.snapshot(), savedPending === note.pendingStroke(), ledger.latest(documentId: note.documentId) == nil,
                  !transferBusy, exportDocument == nil else { return false }
        }
        return true
    }
    private func retireCurrent() {
        guard let note = current else { return }
        precondition(editors.isEmpty && !note.hasActiveStroke)
        flushReadingPositionNow()
        cancelScheduledReadingPositionCapture()
        precondition(note.hasPendingStroke ? note.retireAfterRecovery(snapshot: note.captureRecovery()) : note.retire())
        retireInk()
        navigationEpoch += 1; current = nil; savedRoot = nil; savedPending = nil
        finishExport(); refresh()
    }
    func flushForBackground() {
        current?.cancelStroke()
        flushReadingPositionNow()
        save()
        retireInk()
    }
    func applyEdit(_ request: PreviewEdit, content: Bool = true) {
        guard let note = current else { return }
        let result = note.edit(request: request)
        guard result.accepted else { status = previewFailureMessage(result.failure); return }
        revision = result.rootRevision // Published even when only the selected PageId changes.
        if !content || request is PreviewEditInsertPage || request is PreviewEditCopyPage ||
           request is PreviewEditDeletePage || request is PreviewEditMovePage || request is PreviewEditSetPaper {
            scheduleReadingPositionCaptureForActiveBinding()
        }
        if content { save() }
    }
    @discardableResult
    func setReadOnly(_ target: Bool) -> Bool {
        guard let note = current else { return false }
        if note.setReadOnly(value: target) {
            revision = note.changeVersion
            status = target
                ? "阅读模式：单指拖动、双指缩放，不会修改笔迹"
                : "已返回编辑模式，当前工具保持不变"
            objectWillChange.send()
            return true
        }
        status = previewFailureMessage(note.lastFailure)
        return false
    }
    @discardableResult
    func jumpToPage(input: String?) -> Bool {
        guard let note = current else { return false }
        guard let index = PageJumpRules.index(input: input, pageCount: Int(note.pageCount)),
              let page = note.pageAt(index: Int32(index)) else {
            status = "请输入 1–\(note.pageCount) 的有效页码"
            return false
        }
        let result = note.edit(request: PreviewEditSelectPage(pageId: page.id.value))
        guard result.accepted else { status = previewFailureMessage(result.failure); return false }
        revision = result.rootRevision
        scheduleReadingPositionCaptureForActiveBinding()
        return true
    }
    @discardableResult
    func applyPageSize(_ size: CGSize?) -> Bool {
        guard let note = current else { return false }
        guard let size else {
            status = "当前视口比例无效，未修改页面尺寸"
            return false
        }
        let result = note.edit(request: PreviewEditSetPaper(
            width: Double(size.width),
            height: Double(size.height),
            paper: note.currentPage.paper
        ))
        guard result.accepted else { status = previewFailureMessage(result.failure); return false }
        revision = result.rootRevision
        save()
        return true
    }
    @discardableResult
    func reorderPage(sourceId: String, targetId: String) -> Bool {
        guard let note = current else { return false }
        guard !note.isReadOnly else {
            status = "阅读模式不能修改笔记"
            return false
        }
        let pageIds = note.snapshot().pages().map { $0.id.value }
        guard let move = PageDragReorder.plan(pageIds: pageIds, sourceId: sourceId, targetId: targetId) else {
            return false
        }
        let result = PageDragReorder.applyMove(note: note, move: move)
        guard result.accepted else {
            status = previewFailureMessage(result.failure)
            return false
        }
        revision = result.rootRevision
        save()
        return true
    }

    // MARK: - Reading Position (ADR-0026 Schema v2)

    private func positionSlot(for documentId: String) -> ReadingPositionSlot {
        if let existing = positionSlots[documentId] { return existing }
        let created = ReadingPositionSlot()
        positionSlots[documentId] = created
        return created
    }

    func bindReadingPositionProvider(
        identity: UUID,
        note: PagedPreviewNotebook,
        viewport: PreviewViewport,
        onLoaded: (() -> Void)? = nil
    ) {
        precondition(Thread.isMainThread)
        guard !note.isMixedMemoryPreview else { return }
        positionBinding = ReadingPositionBinding(
            identity: identity, documentId: note.documentId, note: note, viewport: viewport, onLoaded: onLoaded
        )
    }

    func unbindReadingPositionProvider(identity: UUID, note: PagedPreviewNotebook, captureDeferred: Bool = true) {
        precondition(Thread.isMainThread)
        guard let binding = positionBinding, binding.identity == identity, binding.documentId == note.documentId else { return }
        if captureDeferred, let slot = positionSlots[note.documentId], let viewport = binding.viewport,
           slot.status != .corrupt,
           (slot.inFlightWrite != nil && slot.dirtyAfterInFlight) || (slot.needsReload && slot.pendingRetry) {
            if let deferred = DeferredReadingPositionTarget.capture(from: note, viewport: viewport) {
                slot.deferredTarget = deferred
            }
        }
        positionBinding = nil
    }

    func prepareReadingPositionRestoreForNewView(_ documentId: String) {
        precondition(Thread.isMainThread)
        guard let slot = positionSlots[documentId] else { return }
        if slot.status == .ready,
           slot.pendingRestoreRecord == nil,
           slot.confirmedRecord != nil,
           slot.inFlightWrite == nil,
           !slot.dirtyAfterInFlight,
           !slot.needsReload {
            slot.pendingRestoreRecord = slot.confirmedRecord
            slot.restoreSettled = false
        }
    }

    func readingPositionStatus(_ documentId: String) -> ReadingPositionStatus {
        precondition(Thread.isMainThread)
        return positionSlots[documentId]?.status ?? .unloaded
    }

    func confirmedReadingPosition(_ documentId: String) -> String? {
        precondition(Thread.isMainThread)
        return positionSlots[documentId]?.confirmedRecord
    }

    func isReadingPositionRestoreSettled(_ documentId: String) -> Bool {
        precondition(Thread.isMainThread)
        return positionSlots[documentId]?.restoreSettled == true
    }

    func hasInFlightReadingPositionWork(_ documentId: String) -> Bool {
        precondition(Thread.isMainThread)
        guard let slot = positionSlots[documentId] else { return false }
        return slot.status == .loading || slot.inFlightWrite != nil
    }

    func hasPendingReadingPositionRetry(_ documentId: String) -> Bool {
        precondition(Thread.isMainThread)
        guard let slot = positionSlots[documentId] else { return false }
        return slot.pendingRetry || slot.needsReload || slot.dirtyAfterInFlight
    }

    func tryRestoreReadingPosition(note: PagedPreviewNotebook, viewport: PreviewViewport) -> Bool? {
        precondition(Thread.isMainThread)
        guard !note.isMixedMemoryPreview else { return nil }
        let slot = positionSlot(for: note.documentId)
        switch slot.status {
        case .unloaded:
            _ = requestReadingPositionLoad(note.documentId, retryAfterLoad: false)
            return nil
        case .loading:
            return nil
        case .corrupt:
            slot.pendingRestoreRecord = nil
            slot.restoreSettled = true
            return false
        case .ready:
            if slot.restoreSettled && slot.pendingRestoreRecord == nil { return nil }
            guard (1.0...1e7).contains(viewport.width), (1.0...1e7).contains(viewport.height),
                  viewport.scale > 0 else { return nil }
            guard let saved = slot.pendingRestoreRecord else {
                slot.restoreSettled = true
                return nil
            }
            if note.hasActiveStroke || note.hasPendingStroke {
                slot.confirmedRecord = saved
                slot.pendingRestoreRecord = nil
                slot.restoreSettled = true
                return false
            }
            let restored = PreviewReadingPosition.shared.restore(
                space: Self.readingPositionWorkspaceId, note: note, viewport: viewport, saved: saved
            )
            // Always keep the valid saved record as previous for subsequent captures even if restore returns false.
            slot.confirmedRecord = saved
            slot.pendingRestoreRecord = nil
            slot.restoreSettled = true
            return restored
        }
    }

    func cancelScheduledReadingPositionCapture() {
        precondition(Thread.isMainThread)
        positionDebounceWorkItem?.cancel()
        positionDebounceWorkItem = nil
    }

    func scheduleReadingPositionCaptureForActiveBinding() {
        precondition(Thread.isMainThread)
        guard let binding = positionBinding,
              let note = binding.note,
              let viewport = binding.viewport,
              current === note else { return }
        scheduleReadingPositionCapture(note: note, viewport: viewport)
    }

    func scheduleReadingPositionCapture(note: PagedPreviewNotebook, viewport: PreviewViewport) {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, !note.isMixedMemoryPreview, current === note else { return }
        cancelScheduledReadingPositionCapture()
        let work = DispatchWorkItem { [weak self, weak note, weak viewport] in
            guard let self, let note, let viewport, self.current === note else { return }
            self.positionDebounceWorkItem = nil
            _ = self.captureAndSaveReadingPosition(note: note, viewport: viewport)
        }
        positionDebounceWorkItem = work
        if readingPositionDebounceInterval <= 0 {
            work.perform()
        } else {
            DispatchQueue.main.asyncAfter(deadline: .now() + readingPositionDebounceInterval, execute: work)
        }
    }

    func flushReadingPositionNow() {
        precondition(Thread.isMainThread)
        cancelScheduledReadingPositionCapture()
        guard let binding = positionBinding,
              let note = binding.note,
              let viewport = binding.viewport,
              current === note else { return }
        _ = captureAndSaveReadingPosition(note: note, viewport: viewport)
    }

    @discardableResult
    func captureAndSaveReadingPosition(
        note: PagedPreviewNotebook,
        viewport: PreviewViewport,
        allowStaleRebase: Bool = true
    ) -> Bool {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, !note.isMixedMemoryPreview else { return false }
        let slot = positionSlot(for: note.documentId)
        switch slot.status {
        case .corrupt:
            return false
        case .unloaded:
            let shouldRetry = slot.needsReload || slot.pendingRetry
            if shouldRetry {
                if let deferred = DeferredReadingPositionTarget.capture(from: note, viewport: viewport) {
                    slot.deferredTarget = deferred
                }
                slot.dirtyAfterInFlight = true
            }
            _ = requestReadingPositionLoad(note.documentId, retryAfterLoad: shouldRetry)
            return false
        case .loading:
            if slot.needsReload || slot.pendingRetry {
                slot.dirtyAfterInFlight = true
                if let deferred = DeferredReadingPositionTarget.capture(from: note, viewport: viewport) {
                    slot.deferredTarget = deferred
                }
            }
            return false
        case .ready:
            guard slot.restoreSettled else { return false }
            if slot.needsReload {
                slot.dirtyAfterInFlight = true
                if let deferred = DeferredReadingPositionTarget.capture(from: note, viewport: viewport) {
                    slot.deferredTarget = deferred
                }
                return requestReadingPositionLoad(note.documentId, retryAfterLoad: true)
            }
            if slot.inFlightWrite != nil {
                slot.dirtyAfterInFlight = true
                if let deferred = DeferredReadingPositionTarget.capture(from: note, viewport: viewport) {
                    slot.deferredTarget = deferred
                }
                return true
            }
            guard let proposed = PreviewReadingPosition.shared.capture(
                space: Self.readingPositionWorkspaceId, note: note, viewport: viewport, previous: slot.confirmedRecord
            ) else { return false }
            if !slot.pendingRetry, let confirmed = slot.confirmedRecord,
               sameReadingPositionCoordinates(confirmed, proposed) {
                slot.dirtyAfterInFlight = false
                slot.deferredTarget = nullTarget()
                return false
            }
            return submitReadingPositionWrite(documentId: note.documentId, slot: slot, proposed: proposed, allowStaleRebase: allowStaleRebase)
        }
    }

    private func nullTarget() -> DeferredReadingPositionTarget? { nil }

    @discardableResult
    func retryReadingPosition(_ documentId: String) -> Bool {
        precondition(Thread.isMainThread)
        guard !ownerRetiring, let slot = positionSlots[documentId] else { return false }
        if slot.status == .corrupt || slot.status == .loading || slot.inFlightWrite != nil { return false }
        if slot.needsReload {
            return requestReadingPositionLoad(documentId, retryAfterLoad: true)
        }
        guard slot.pendingRetry || slot.dirtyAfterInFlight else { return false }
        return flushCoalescedReadingPosition(documentId: documentId, slot: slot, allowStaleRebase: true)
    }

    private func applyReadingPositionRead(_ documentId: String, read: ReadingPositionIoRead) {
        let slot = positionSlot(for: documentId)
        if slot.inFlightWrite != nil || slot.status == .loading || slot.status == .corrupt { return }
        switch read {
        case .result(let value):
            switch value {
            case .missing:
                slot.status = .ready
                slot.confirmedRecord = nil
                slot.pendingRestoreRecord = nil
                slot.restoreSettled = true
                slot.needsReload = false
            case .valid(let recordText):
                slot.status = .ready
                slot.confirmedRecord = recordText
                slot.pendingRestoreRecord = recordText
                slot.restoreSettled = false
                slot.needsReload = false
            case .corrupt:
                slot.status = .corrupt
                slot.pendingRestoreRecord = nil
                slot.restoreSettled = true
                slot.needsReload = false
                slot.dirtyAfterInFlight = false
                slot.deferredTarget = nil
                slot.pendingRetry = false
                slot.lastAttemptedRecord = nil
            }
        case .failed:
            slot.status = .unloaded
            slot.needsReload = true
            slot.pendingRestoreRecord = nil
            slot.restoreSettled = true
        }
    }

    @discardableResult
    private func requestReadingPositionLoad(_ documentId: String, retryAfterLoad: Bool) -> Bool {
        guard !ownerRetiring else { return false }
        let slot = positionSlot(for: documentId)
        if slot.status == .corrupt || slot.status == .loading || slot.inFlightWrite != nil { return false }
        slot.status = .loading
        request(input: (directory, documentId), bytes: Self.readingPositionWorkBytes, compute: { input -> ReadingPositionIoRead in
            let dbURL = input.0.appendingPathComponent(UnifiedStorageSchemaV1.databaseFileName)
            guard FileManager.default.fileExists(atPath: dbURL.path) else {
                return .result(.missing)
            }
            do {
                return .result(try PreviewStore(input.0).loadReadingPosition(input.1))
            } catch {
                return .failed
            }
        }, rejected: {
            slot.status = .unloaded
            slot.needsReload = true
        }) { result in
            switch result {
            case .succeeded(let read):
                switch read {
                case .result(let value):
                    switch value {
                    case .missing:
                        slot.status = .ready
                        slot.confirmedRecord = nil
                        slot.needsReload = false
                        slot.lastAttemptedRecord = nil
                        if retryAfterLoad {
                            slot.restoreSettled = true
                            slot.pendingRestoreRecord = nil
                            if slot.dirtyAfterInFlight || slot.pendingRetry {
                                slot.dirtyAfterInFlight = false
                                _ = self.flushCoalescedReadingPosition(documentId: documentId, slot: slot, allowStaleRebase: true)
                            }
                        } else {
                            slot.pendingRestoreRecord = nil
                            slot.restoreSettled = true
                        }
                    case .valid(let recordText):
                        slot.status = .ready
                        slot.confirmedRecord = recordText
                        slot.needsReload = false
                        if retryAfterLoad {
                            slot.restoreSettled = true
                            slot.pendingRestoreRecord = nil
                            let matchedLastAttempt = slot.lastAttemptedRecord.map {
                                sameReadingPositionCoordinates(recordText, $0)
                            } ?? false
                            if matchedLastAttempt && !slot.dirtyAfterInFlight {
                                slot.lastAttemptedRecord = nil
                                slot.pendingRetry = false
                                slot.deferredTarget = nil
                            } else if slot.dirtyAfterInFlight || slot.pendingRetry {
                                slot.lastAttemptedRecord = nil
                                slot.dirtyAfterInFlight = false
                                _ = self.flushCoalescedReadingPosition(documentId: documentId, slot: slot, allowStaleRebase: true)
                            }
                        } else {
                            slot.pendingRestoreRecord = recordText
                            slot.restoreSettled = false
                            if self.positionBinding?.documentId == documentId {
                                self.positionBinding?.onLoaded?()
                            }
                        }
                    case .corrupt:
                        slot.status = .corrupt
                        slot.needsReload = false
                        slot.dirtyAfterInFlight = false
                        slot.deferredTarget = nil
                        slot.pendingRetry = false
                        slot.lastAttemptedRecord = nil
                        slot.pendingRestoreRecord = nil
                        slot.restoreSettled = true
                    }
                case .failed:
                    slot.status = .unloaded
                    slot.needsReload = true
                    slot.restoreSettled = true
                }
            case .outcomeUnknown:
                slot.status = .unloaded
                slot.needsReload = true
                slot.restoreSettled = true
            }
        }
        return true
    }

    @discardableResult
    private func submitReadingPositionWrite(
        documentId: String,
        slot: ReadingPositionSlot,
        proposed: String,
        allowStaleRebase: Bool
    ) -> Bool {
        let previousDeferred = slot.deferredTarget
        slot.inFlightWrite = proposed
        slot.lastAttemptedRecord = proposed
        slot.dirtyAfterInFlight = false
        slot.pendingRetry = false
        slot.deferredTarget = nil
        request(input: (directory, documentId, proposed, beforeReadingPositionCommit), bytes: Self.readingPositionWorkBytes, compute: { input in
            try FileManager.default.createDirectory(at: input.0, withIntermediateDirectories: true)
            return try PreviewStore(input.0).saveReadingPosition(
                input.1, proposedRecord: input.2, workspaceId: Self.readingPositionWorkspaceId, beforeCommit: input.3
            )
        }, rejected: {
            slot.inFlightWrite = nil
            slot.pendingRetry = true
            slot.dirtyAfterInFlight = true
            if slot.deferredTarget == nil { slot.deferredTarget = previousDeferred }
        }) { result in
            switch result {
            case .succeeded(let writeResult):
                switch writeResult.outcome {
                case .saved, .replayed:
                    slot.confirmedRecord = writeResult.storedRecord ?? proposed
                    slot.inFlightWrite = nil
                    slot.lastAttemptedRecord = nil
                    slot.needsReload = false
                    slot.pendingRetry = false
                    if slot.dirtyAfterInFlight {
                        slot.dirtyAfterInFlight = false
                        _ = self.flushCoalescedReadingPosition(documentId: documentId, slot: slot, allowStaleRebase: true)
                    } else {
                        slot.deferredTarget = nil
                    }
                case .rejectedCorruptExisting:
                    slot.status = .corrupt
                    slot.inFlightWrite = nil
                    slot.lastAttemptedRecord = nil
                    slot.dirtyAfterInFlight = false
                    slot.deferredTarget = nil
                    slot.pendingRetry = false
                    slot.needsReload = false
                case .rejectedInvalidOrStale:
                    let previousConfirmed = slot.confirmedRecord
                    let remoteStored = writeResult.storedRecord
                    slot.inFlightWrite = nil
                    slot.lastAttemptedRecord = nil
                    slot.pendingRetry = false
                    if let remoteStored,
                       PreviewReadingPosition.shared.accepts(
                        space: Self.readingPositionWorkspaceId, document: documentId,
                        current: remoteStored, proposed: remoteStored
                       ) {
                        slot.confirmedRecord = remoteStored
                        if allowStaleRebase && slot.dirtyAfterInFlight && remoteStored != previousConfirmed {
                            slot.dirtyAfterInFlight = false
                            _ = self.flushCoalescedReadingPosition(documentId: documentId, slot: slot, allowStaleRebase: false)
                        } else {
                            slot.dirtyAfterInFlight = false
                            slot.deferredTarget = nil
                        }
                    } else {
                        slot.dirtyAfterInFlight = false
                        slot.deferredTarget = nil
                    }
                }
            case .outcomeUnknown:
                slot.inFlightWrite = nil
                slot.needsReload = true
                slot.pendingRetry = true
                if slot.deferredTarget == nil { slot.deferredTarget = previousDeferred }
            }
        }
        return true
    }

    @discardableResult
    private func flushCoalescedReadingPosition(
        documentId: String,
        slot: ReadingPositionSlot,
        allowStaleRebase: Bool
    ) -> Bool {
        guard !ownerRetiring, slot.status == .ready, slot.inFlightWrite == nil, !slot.needsReload else {
            return false
        }
        let proposed: String?
        if let binding = positionBinding, binding.documentId == documentId,
           let liveNote = binding.note, let liveViewport = binding.viewport,
           current === liveNote {
            proposed = PreviewReadingPosition.shared.capture(
                space: Self.readingPositionWorkspaceId, note: liveNote, viewport: liveViewport, previous: slot.confirmedRecord
            )
        } else {
            proposed = slot.deferredTarget?.encode(
                space: Self.readingPositionWorkspaceId, documentId: documentId, previous: slot.confirmedRecord
            )
        }
        guard let proposed else {
            slot.pendingRetry = false
            slot.deferredTarget = nil
            return false
        }
        if let confirmed = slot.confirmedRecord, sameReadingPositionCoordinates(confirmed, proposed) {
            slot.pendingRetry = false
            slot.deferredTarget = nil
            return false
        }
        return submitReadingPositionWrite(documentId: documentId, slot: slot, proposed: proposed, allowStaleRebase: allowStaleRebase)
    }
}

enum PageSizePresets {
    static let shortEdge = 595.0
    static let a4LongEdge = 842.0
    static let maxEdge = 14_400.0

    static func a4(landscape: Bool) -> CGSize {
        landscape ? CGSize(width: a4LongEdge, height: shortEdge) : CGSize(width: shortEdge, height: a4LongEdge)
    }

    static func screen(viewportWidth: Double, viewportHeight: Double) -> CGSize? {
        guard viewportWidth.isFinite, viewportHeight.isFinite, viewportWidth > 0, viewportHeight > 0 else {
            return nil
        }
        let short = min(viewportWidth, viewportHeight)
        let width = viewportWidth / short * shortEdge
        let height = viewportHeight / short * shortEdge
        guard width.isFinite, height.isFinite,
              (1.0...maxEdge).contains(width), (1.0...maxEdge).contains(height) else {
            return nil
        }
        return CGSize(width: width, height: height)
    }
}

enum PageJumpRules {
    static func index(input: String?, pageCount: Int) -> Int? {
        guard pageCount > 0, let raw = input?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        guard raw.allSatisfy({ $0.isASCII && $0.isNumber }), let pageNumber = Int(raw) else {
            return nil
        }
        guard (1...pageCount).contains(pageNumber) else { return nil }
        return pageNumber - 1
    }
}

struct PageDragMove: Equatable {
    let sourceId: String
    let beforePageId: String?
}

enum PageDragReorder {
    static func plan(pageIds: [String], sourceId: String, targetId: String) -> PageDragMove? {
        guard let from = pageIds.firstIndex(of: sourceId),
              let to = pageIds.firstIndex(of: targetId),
              from != to else {
            return nil
        }
        let before: String? = from < to
            ? (to + 1 < pageIds.count ? pageIds[to + 1] : nil)
            : targetId
        return PageDragMove(sourceId: sourceId, beforePageId: before)
    }

    static func applyMove(note: PagedPreviewNotebook, move: PageDragMove) -> PreviewEditResult {
        let current = note.currentPageId.value
        let selected = note.edit(request: PreviewEditSelectPage(pageId: move.sourceId))
        if !selected.accepted { return selected }
        let result = note.edit(request: PreviewEditMovePage(beforePageId: move.beforePageId))
        if current != move.sourceId {
            _ = note.edit(request: PreviewEditSelectPage(pageId: current))
        }
        return result
    }
}

enum ViewportZoomFormatter {
    static let minZoom = PreviewViewport.companion.MIN_ZOOM
    static let maxZoom = PreviewViewport.companion.MAX_ZOOM

    static func clamped(_ zoom: Double) -> Double {
        guard zoom.isFinite else { return 1.0 }
        return min(maxZoom, max(minZoom, zoom))
    }

    static func percentageText(zoom: Double) -> String {
        "\(Int((clamped(zoom) * 100.0).rounded()))%"
    }
}

private struct PageThumbnailDropDelegate: DropDelegate {
    let targetId: String
    let isReadOnly: Bool
    @Binding var draggingPageId: String?
    let onReorder: (String, String) -> Void

    func validateDrop(info: DropInfo) -> Bool {
        !isReadOnly && (draggingPageId != nil || info.hasItemsConforming(to: [.plainText]))
    }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        DropProposal(operation: isReadOnly ? .forbidden : .move)
    }

    func performDrop(info: DropInfo) -> Bool {
        guard !isReadOnly else { draggingPageId = nil; return false }
        if let sourceId = draggingPageId {
            draggingPageId = nil
            if sourceId != targetId { onReorder(sourceId, targetId) }
            return true
        }
        guard let provider = info.itemProviders(for: [.plainText]).first else { return false }
        provider.loadObject(ofClass: NSString.self) { object, _ in
            guard let sourceId = object as? String, sourceId != targetId else { return }
            DispatchQueue.main.async { onReorder(sourceId, targetId) }
        }
        return true
    }
}

private struct PageThumbnailStripView: View {
    let note: PagedPreviewNotebook
    let revision: Int64
    let isReadOnly: Bool
    let onSelect: (String) -> Void
    let onReorder: (String, String) -> Void
    @State private var draggingPageId: String?

    var body: some View {
        let root = note.snapshot()
        let pages = root.pages()
        let strokesByLayer = groupedStrokes(root: root)
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(Array(pages.enumerated()), id: \.element.id.value) { index, page in
                    let pageId = page.id.value
                    let isCurrent = page.id == note.currentPageId
                    VStack(spacing: 3) {
                        Canvas { context, size in
                            drawThumbnail(context: &context, size: size, page: page,
                                          strokes: strokesByLayer[page.layerId.value] ?? [], current: isCurrent)
                        }
                        .frame(width: 68, height: 90)
                        .background(Color(white: 0.96))
                        .clipShape(RoundedRectangle(cornerRadius: 6))
                        .overlay(
                            RoundedRectangle(cornerRadius: 6)
                                .stroke(isCurrent ? Color(red: 0.21, green: 0.41, blue: 0.75) : Color(white: 0.75),
                                        lineWidth: isCurrent ? 2 : 1)
                        )
                        Text(isCurrent ? "第 \(index + 1) 页 · 当前" : "第 \(index + 1) 页")
                            .font(.caption2)
                            .foregroundStyle(isCurrent ? Color(red: 0.21, green: 0.41, blue: 0.75) : .secondary)
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { onSelect(pageId) }
                    .onDrag {
                        guard !isReadOnly else { return NSItemProvider() }
                        draggingPageId = pageId
                        return NSItemProvider(object: pageId as NSString)
                    }
                    .onDrop(of: [.plainText], delegate: PageThumbnailDropDelegate(
                        targetId: pageId, isReadOnly: isReadOnly,
                        draggingPageId: $draggingPageId, onReorder: onReorder))
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel("第 \(index + 1) 页\(isCurrent ? "，当前页" : "")")
                    .accessibilityIdentifier("page-thumbnail-\(index + 1)")
                }
            }.padding(.horizontal)
        }
        .frame(height: 112)
        .accessibilityIdentifier("page-thumbnail-strip")
    }

    private func groupedStrokes(root: DocumentRoot) -> [String: [StrokeObject]] {
        var result: [String: [StrokeObject]] = [:]
        for stroke in root.scene.objects() {
            result[stroke.layerId.value, default: []].append(stroke)
        }
        return result
    }

    private func drawThumbnail(context: inout GraphicsContext, size: CGSize, page: PageDescriptor,
                               strokes: [StrokeObject], current: Bool) {
        let padding: CGFloat = 4
        let availW = max(1, size.width - padding * 2)
        let availH = max(1, size.height - padding * 2)
        let scale = min(availW / CGFloat(page.width), availH / CGFloat(page.height))
        let drawW = CGFloat(page.width) * scale
        let drawH = CGFloat(page.height) * scale
        let originX = padding + (availW - drawW) / 2
        let originY = padding + (availH - drawH) / 2
        let pageRect = CGRect(x: originX, y: originY, width: drawW, height: drawH)
        context.fill(Path(pageRect), with: .color(.white))
        context.drawLayer { layer in
            layer.clip(to: Path(pageRect))
            layer.translateBy(x: originX, y: originY)
            layer.scaleBy(x: scale, y: scale)
            let spacing = max(24.0, max(page.width, page.height) / 80.0)
            let guideColor = Color(white: 0.88)
            if page.paper == .ruled || page.paper == .grid {
                var guide = Path()
                for y in stride(from: spacing, to: page.height, by: spacing) {
                    guide.move(to: CGPoint(x: 0, y: y))
                    guide.addLine(to: CGPoint(x: page.width, y: y))
                }
                if page.paper == .grid {
                    for x in stride(from: spacing, to: page.width, by: spacing) {
                        guide.move(to: CGPoint(x: x, y: 0))
                        guide.addLine(to: CGPoint(x: x, y: page.height))
                    }
                }
                layer.stroke(guide, with: .color(guideColor), lineWidth: 1 / max(scale, 0.01))
            } else if page.paper == .dots {
                for x in stride(from: spacing, to: page.width, by: spacing) {
                    for y in stride(from: spacing, to: page.height, by: spacing) {
                        let dot = CGRect(x: x - 1, y: y - 1, width: 2, height: 2)
                        layer.fill(Path(ellipseIn: dot), with: .color(guideColor))
                    }
                }
            }
            for stroke in strokes {
                let samples = stroke.samples
                guard samples.size > 0 else { continue }
                let m = stroke.transform
                let transform = CGAffineTransform(a: m.a, b: m.b, c: m.c, d: m.d, tx: m.tx, ty: m.ty)
                let color = Color(uiColor: inkColor(BrushDisplayRules.shared.displayArgb(brush: stroke.brush)))
                let width = CGFloat(stroke.brush.width)
                let start = CGPoint(x: samples.x(index: 0), y: samples.y(index: 0)).applying(transform)
                if samples.size == 1 {
                    let dot = CGRect(x: start.x - width / 2, y: start.y - width / 2, width: width, height: width)
                    layer.fill(Path(ellipseIn: dot), with: .color(color))
                } else {
                    var path = Path()
                    path.move(to: start)
                    for i in 1..<samples.size {
                        path.addLine(to: CGPoint(x: samples.x(index: i), y: samples.y(index: i)).applying(transform))
                    }
                    layer.stroke(path, with: .color(color),
                                 style: StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round))
                }
            }
        }
    }
}

/// Per-window presentation only. The original Model remains the single content/storage owner.
final class PreviewWindowState: ObservableObject {
    let identity = UUID()
    let model: PreviewModel
    @Published private(set) var documentId: String?
    private var visible = false
    private var request: UUID?
    private weak var inputView: InkUIView?
    private var inputOperation: String?
    init(model: PreviewModel) {
        precondition(Thread.isMainThread)
        self.model = model; documentId = model.current?.documentId
    }
    var current: PagedPreviewNotebook? {
        precondition(Thread.isMainThread)
        guard visible, model.hasEditor(identity), model.current?.documentId == documentId else { return nil }
        return model.current
    }
    func appear() {
        precondition(Thread.isMainThread)
        visible = true
        if let id = documentId, !model.attachEditor(identity, documentId: id) { documentId = nil }
        else { objectWillChange.send() }
    }
    func disappear() {
        precondition(Thread.isMainThread)
        request = nil; cancelInput()
        if current != nil { model.save() }
        model.finishEditorExport(identity, request: model.exportRequest); model.forgetEditor(identity)
        visible = false; inputView = nil
    }
    func bindInput(_ view: InkUIView) { precondition(Thread.isMainThread); inputView = view }
    func acceptedInput(from view: InkUIView) {
        precondition(Thread.isMainThread)
        guard inputView === view, current === view.note else { return }
        inputOperation = view.note.activeInputOperationId
    }
    func cancelInput() {
        precondition(Thread.isMainThread)
        inputView?.cancelInk()
        // Explicit window cancellation also works if UIKit has already dropped its View.
        // A stale window can never cancel a later stroke accepted by another surface.
        if let operation = inputOperation, let note = current, note.activeInputOperationId == operation { note.cancelStroke() }
        inputOperation = nil
    }
    private func join(_ note: PagedPreviewNotebook) {
        guard visible, model.attachEditor(identity, documentId: note.documentId) else { return }
        documentId = note.documentId
    }
    func create() {
        precondition(Thread.isMainThread)
        request = nil
        if let note = model.createForEditor() { join(note) }
    }
    func open(_ id: String) {
        precondition(Thread.isMainThread)
        let token = UUID(); request = token
        model.openForEditor(id, isRequested: { [weak self] in
            guard let self else { return false }
            return self.visible && self.request == token
        }) { [weak self] note in
            guard let self, self.visible, self.request == token else { return }
            self.request = nil; self.join(note)
        }
    }
    func importCopy(_ url: URL) {
        precondition(Thread.isMainThread)
        let token = UUID(); request = token
        model.importCopy(url, isRequested: { [weak self] in
            guard let self else { return false }
            return self.visible && self.request == token
        }) { [weak self] note in
            guard let self, self.visible, self.request == token else { return }
            self.request = nil; self.join(note)
        }
    }
    @discardableResult func leave() -> PreviewEditorDeparture {
        precondition(Thread.isMainThread)
        request = nil; cancelInput()
        guard let id = documentId else { return .stale }
        let result = model.leaveEditor(identity, documentId: id)
        if result == .detached || result == .documentClosed || result == .stale { documentId = nil; inputView = nil }
        return result
    }
    func prepareExport() { if current != nil { cancelInput(); model.prepareExport(editor: identity) } }
    var ownsExport: Bool { model.exportEditor == identity }
    var exportRequest: UUID? { ownsExport ? model.exportRequest : nil }
    func isExportRequest(_ request: UUID) -> Bool { ownsExport && model.exportRequest == request }
    func finishExport(request: UUID? = nil) { model.finishEditorExport(identity, request: request ?? exportRequest) }
}

/** Preview-only host persistence for pen slots; the document codec is unchanged. */
private final class PenSlotStore {
    private let defaults: UserDefaults
    private let key = "notecore-preview-pens.slots-v1"
    init(defaults: UserDefaults = .standard) { self.defaults = defaults }
    func load() -> PenSlotState {
        if let raw = defaults.string(forKey: key), let state = PenSlotRules.shared.decode(value: raw) {
            return state
        }
        return PenSlotRules.shared.defaults()
    }
    func save(_ state: PenSlotState) {
        guard let raw = PenSlotRules.shared.encode(state: state) else { return }
        defaults.set(raw, forKey: key)
    }
}

@main
struct NoteCorePreviewApp: App {
    @StateObject private var model = PreviewModel()
    @StateObject private var pdfLibrary = PDFLibraryModel()
    @Environment(\.scenePhase) private var scenePhase
    var body: some Scene {
        WindowGroup {
            PreviewRoot(model: model, pdfLibrary: pdfLibrary).preferredColorScheme(.light)
        }
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { model.flushForBackground() } else { model.resumeFromBackground() }
        }
    }
}

struct PreviewRoot: View {
    @ObservedObject var model: PreviewModel
    @ObservedObject var pdfLibrary: PDFLibraryModel
    @StateObject private var window: PreviewWindowState
    init(model: PreviewModel, pdfLibrary: PDFLibraryModel = PDFLibraryModel(), window: PreviewWindowState? = nil) {
        self.model = model
        self.pdfLibrary = pdfLibrary
        _window = StateObject(wrappedValue: window ?? PreviewWindowState(model: model))
    }
    @State private var penState = PenSlotRules.shared.defaults()
    @State private var tool: InkTool = .pen
    @State private var finger = true
    @State private var renaming = false
    @State private var title = ""
    @State private var importing = false
    @State private var exporting = false
    @State private var exportingRequest: UUID?
    @State private var deletingPage = false
    @State private var viewportRequest = 0
    @State private var viewportRatio = 0.0
    @State private var viewportZoom = 1.0
    @State private var canvasBounds: CGSize = .zero
    @State private var showThumbnails = false
    @State private var jumpingPage = false
    @State private var jumpPageText = ""
    @State private var showSharedPDFSheet = false
    @State private var creatingFolder = false
    @State private var createFolderParentId: String?
    @State private var folderNameDraft = ""
    @State private var renamingFolder: LocalFolder?
    @State private var deletingFolder: LocalFolder?
    @State private var trashingFolder: LocalFolder?
    @State private var restoringFolderGroup: LocalTrashedFolderGroup?
    @State private var pendingTrashPurge: LocalTrashPurgeSnapshot?
    @State private var movingFolder: LocalFolder?
    @State private var movingNote: LocalNote?
    @State private var searchDraft = ""
    @State private var textBoxSession: TextBoxOverlaySession?
    @State private var textBoxOverlayRef = TextBoxOverlayRef()
    @State private var pickingImageFromFiles = false
    @State private var pickingImageFromPhotos = false
    @State private var imagePickerTargetNote: PagedPreviewNotebook?
    @State private var selectedImageId: String?
    private func reconcileSelectedImage(note: PagedPreviewNotebook) {
        if let sel = selectedImageId, ImageOrderSessionFacade.shared.findImage(notebook: note, id: sel) == nil {
            selectedImageId = nil
        }
    }
    private let penStore = PenSlotStore()
    private let colorControls: [(raw: UInt32, id: String)] = [
        (0xff253247, "ink"), (0xff3568be, "blue"), (0xffce4d52, "red"), (0xff21816b, "green"),
    ]
    private let widthControls: [(value: Double, id: String)] = [
        (2.5, "fine"), (5.0, "medium"), (9.0, "coarse"),
    ]
    private var activePen: PenSlot { penState.slots[Int(penState.activeIndex)] }
    private func accessibilitySummary(_ slot: PenSlot) -> String {
        let hex = String(format: "%08x", UInt32(bitPattern: slot.argb))
        return "\(slot.kind) #\(hex) \(slot.width)"
    }
    private func updateActivePen(kind: BrushKind? = nil, argb: Int32? = nil, width: Double? = nil) {
        let slot = activePen
        guard let next = PenSlotRules.shared.update(state: penState, index: penState.activeIndex,
            kind: kind ?? slot.kind, argb: argb ?? slot.argb, width: width ?? slot.width) else { return }
        commitPenState(next)
    }
    private func commitPenState(_ next: PenSlotState) {
        window.cancelInput(); penState = next; penStore.save(next)
    }
    private func handleTextCanvasTap(_ point: CGPoint, note: PagedPreviewNotebook) {
        if textBoxSession != nil {
            if let overlay = textBoxOverlayRef.view, !overlay.isCompositionConfirmed {
                model.status = "中文输入组合未完成，请先确认候选或取消"
                return
            }
            if textBoxOverlayRef.view?.commitAndClose(forceFinish: false) == true {
                textBoxSession = nil
            }
            return
        }
        guard tool == .text, !note.isReadOnly else { return }
        if note.hasActiveStroke {
            window.cancelInput()
        }
        guard !note.hasActiveStroke else {
            model.status = "请先完成当前笔画再编辑文本框"
            return
        }
        if let hit = TextBoxSessionFacade.shared.hitTestTextBox(
            notebook: note,
            sceneX: Double(point.x),
            sceneY: Double(point.y),
            availableFonts: Set<String>()
        ) {
            textBoxSession = TextBoxOverlaySession(
                token: UUID(),
                boxId: hit.id,
                x: hit.x,
                y: hit.y,
                width: hit.width,
                height: hit.height,
                initialText: hit.text,
                initialStyle: .fromSharedStyle(hit.style)
            )
        } else {
            textBoxSession = TextBoxOverlaySession(
                token: UUID(),
                boxId: nil,
                x: Double(point.x),
                y: Double(point.y),
                width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
                height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT,
                initialText: "",
                initialStyle: TextBoxOverlayView.Style()
            )
        }
    }
    private func dismissTextBoxForSwitch() {
        guard textBoxSession != nil else { return }
        if let overlay = textBoxOverlayRef.view, !overlay.isCompositionConfirmed {
            overlay.cancelCurrent()
            textBoxSession = nil
            model.status = "中文输入组合未完成，已取消未确认草稿"
            return
        }
        if textBoxOverlayRef.view?.commitAndClose(forceFinish: false) == true {
            textBoxSession = nil
        } else {
            textBoxOverlayRef.view?.cancelCurrent()
            textBoxSession = nil
        }
    }
    var body: some View {
        let exportAtRender = exportingRequest
        return ZStack {
            if let note = window.current {
                VStack(spacing: 8) {
                    HStack {
                        Button("返回") { dismissTextBoxForSwitch(); selectedImageId = nil; window.leave() }
                        Spacer()
                        Button(note.title) { window.cancelInput(); title = note.title; renaming = true }
                            .font(.headline).lineLimit(1).disabled(note.isReadOnly)
                            .accessibilityIdentifier("note-title")
                        Spacer(); Button("保存") { model.retryRetainedWrites(); model.save() }
                        Button("导出") { window.prepareExport() }.disabled(model.transferBusy)
                    }.padding(.horizontal)
                    HStack {
                        Button("撤销") { dismissTextBoxForSwitch(); model.applyEdit(PreviewEditUndo.shared); reconcileSelectedImage(note: note) }.disabled(!note.canUndo || note.isReadOnly)
                        Button("重做") { dismissTextBoxForSwitch(); model.applyEdit(PreviewEditRedo.shared); reconcileSelectedImage(note: note) }.disabled(!note.canRedo || note.isReadOnly)
                        Spacer()
                        Button(note.isReadOnly ? "退出阅读" : "阅读模式") {
                            dismissTextBoxForSwitch()
                            window.cancelInput()
                            _ = model.setReadOnly(!note.isReadOnly)
                        }
                        .accessibilityIdentifier("toggle-read-only")
                        Toggle("手指书写", isOn: $finger).fixedSize().disabled(note.isReadOnly)
                    }.padding(.horizontal)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 14) {
                            ForEach(Array(penState.slots.indices), id: \.self) { index in
                                let slot = penState.slots[index]
                                Button {
                                    if let next = PenSlotRules.shared.select(state: penState, index: Int32(index)) {
                                        commitPenState(next)
                                    }
                                } label: {
                                    Text((slot.kind == .highlighter ? "荧" : "") + "\(index + 1)" +
                                        (index == Int(penState.activeIndex) ? "✓" : ""))
                                        .foregroundStyle(Color(uiColor: inkColor(slot.argb)))
                                }
                                .accessibilityLabel("笔槽\(index + 1)")
                                .accessibilityIdentifier("pen-slot-\(index + 1)")
                                .accessibilityValue(index == Int(penState.activeIndex) ? "当前 \(accessibilitySummary(slot))" : "")
                            }
                            Button("重置笔槽") {
                                if let next = PenSlotRules.shared.reset(state: penState) { commitPenState(next) }
                            }
                            .accessibilityIdentifier("reset-pen-slots")
                            ForEach(colorControls, id: \.id) { control in
                                Button { updateActivePen(argb: Int32(bitPattern: control.raw)) } label: {
                                    Circle().fill(Color(uiColor: inkColor(Int32(bitPattern: control.raw)))).frame(width: 25, height: 25)
                                        .overlay(Circle().stroke(activePen.argb == Int32(bitPattern: control.raw) ? .gray : .clear, lineWidth: 3))
                                }
                                .accessibilityLabel("笔颜色")
                                .accessibilityIdentifier("pen-color-\(control.id)")
                            }
                            ForEach(widthControls, id: \.id) { control in
                                Button(control.value == 2.5 ? "细" : control.value == 5 ? "中" : "粗") {
                                    updateActivePen(width: control.value)
                                }
                                .accessibilityIdentifier("pen-width-\(control.id)")
                            }
                            Button(activePen.kind == .highlighter ? "荧光✓" : "荧光") {
                                updateActivePen(kind: activePen.kind == .highlighter ? .monoline : .highlighter)
                            }
                            .accessibilityLabel("荧光笔")
                            .accessibilityIdentifier("pen-kind-highlighter")
                        }.padding(.horizontal)
                    }.frame(height: 36)
                    .accessibilityIdentifier("pen-slots")
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 16) {
                            Button(tool == .pen ? "钢笔✓" : "钢笔") { dismissTextBoxForSwitch(); window.cancelInput(); selectedImageId = nil; tool = .pen }.accessibilityLabel("钢笔工具").disabled(note.isReadOnly)
                            Button(tool == .eraser ? "橡皮✓" : "橡皮") { dismissTextBoxForSwitch(); window.cancelInput(); selectedImageId = nil; tool = .eraser }.accessibilityLabel("橡皮工具").disabled(note.isReadOnly)
                            Button(tool == .lasso ? "套索✓" : "套索") { dismissTextBoxForSwitch(); window.cancelInput(); selectedImageId = nil; tool = .lasso }.accessibilityLabel("套索工具").disabled(note.isReadOnly)
                            Button(tool == .text ? "文本✓" : "文本") { window.cancelInput(); selectedImageId = nil; tool = .text }.accessibilityLabel("文本工具").accessibilityIdentifier("tool-text").disabled(note.isReadOnly)
                            Button(tool == .image ? "图片✓" : "图片") { dismissTextBoxForSwitch(); window.cancelInput(); tool = .image }.accessibilityLabel("图片工具").accessibilityIdentifier("tool-image").disabled(note.isReadOnly)
                            Menu("插图") {
                                Button("从文件插图") {
                                    dismissTextBoxForSwitch()
                                    window.cancelInput()
                                    imagePickerTargetNote = note
                                    pickingImageFromFiles = true
                                }
                                .accessibilityIdentifier("insert-image-files")
                                Button("从相册插图") {
                                    dismissTextBoxForSwitch()
                                    window.cancelInput()
                                    imagePickerTargetNote = note
                                    pickingImageFromPhotos = true
                                }
                                .accessibilityIdentifier("insert-image-photos")
                            }
                            .accessibilityLabel("插入图片")
                            .accessibilityIdentifier("insert-image-menu")
                            .disabled(note.isReadOnly || model.transferBusy)
                            Button("删选") { model.applyEdit(PreviewEditDeleteSelection.shared) }.accessibilityLabel("删除选区").disabled(note.isReadOnly)
                        }.padding(.horizontal)
                    }
                    HStack(spacing: 16) {
                        Button("缩小") { viewportRatio = 1.0 / 1.5; viewportRequest += 1 }
                            .accessibilityIdentifier("viewport-zoom-out")
                        Text(ViewportZoomFormatter.percentageText(zoom: viewportZoom))
                            .font(.caption.monospacedDigit())
                            .accessibilityIdentifier("viewport-zoom-label")
                            .accessibilityValue(ViewportZoomFormatter.percentageText(zoom: viewportZoom))
                        Button("放大") { viewportRatio = 1.5; viewportRequest += 1 }
                            .accessibilityIdentifier("viewport-zoom-in")
                        Button("适合页面") { viewportRatio = 0; viewportRequest += 1 }
                            .accessibilityIdentifier("viewport-zoom-reset")
                        Text("25%–400%").font(.caption2).foregroundStyle(.secondary)
                    }.padding(.horizontal)
                    HStack(spacing: 8) {
                        Button {
                            if let page = note.pageAt(index: note.currentPageIndex - 1) {
                                model.applyEdit(PreviewEditSelectPage(pageId: page.id.value), content: false)
                            }
                        } label: {
                            Image(systemName: "chevron.left").frame(width: 44, height: 44)
                        }.accessibilityLabel("上一页").disabled(note.currentPageIndex == 0)
                        Button {
                            window.cancelInput()
                            jumpPageText = "\(note.currentPageIndex + 1)"
                            jumpingPage = true
                        } label: {
                            Text("\(note.currentPageIndex + 1)/\(note.pageCount)").monospacedDigit().fixedSize()
                        }
                        .accessibilityIdentifier("page-jump-button")
                        .accessibilityLabel("当前页码")
                        .accessibilityValue("\(note.currentPageIndex + 1)/\(note.pageCount)")
                        Button {
                            if let page = note.pageAt(index: note.currentPageIndex + 1) {
                                model.applyEdit(PreviewEditSelectPage(pageId: page.id.value), content: false)
                            }
                        } label: {
                            Image(systemName: "chevron.right").frame(width: 44, height: 44)
                        }.accessibilityLabel("下一页").disabled(note.currentPageIndex == note.pageCount - 1)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 16) {
                                Button(showThumbnails ? "缩略图✓" : "缩略图") { showThumbnails.toggle() }
                                    .accessibilityIdentifier("toggle-thumbnails")
                                Button("加页") { model.applyEdit(PreviewEditInsertPage.shared) }.disabled(note.isReadOnly)
                                Button("复制页") { model.applyEdit(PreviewEditCopyPage.shared) }.disabled(note.isReadOnly)
                                Button("删页") { window.cancelInput(); deletingPage = true }.disabled(note.isReadOnly)
                                Button("前移") {
                                    if let page = note.pageAt(index: note.currentPageIndex - 1) {
                                        model.applyEdit(PreviewEditMovePage(beforePageId: page.id.value))
                                    }
                                }
                                    .disabled(note.currentPageIndex == 0 || note.isReadOnly)
                                Button("后移") {
                                    let index = note.currentPageIndex
                                    if note.pageAt(index: index + 1) != nil {
                                        model.applyEdit(PreviewEditMovePage(beforePageId: note.pageAt(index: index + 2)?.id.value))
                                    }
                                }.disabled(note.currentPageIndex == note.pageCount - 1 || note.isReadOnly)
                                Menu("尺寸") {
                                    Button("A4 纵向") { _ = model.applyPageSize(PageSizePresets.a4(landscape: false)) }
                                    Button("A4 横向") { _ = model.applyPageSize(PageSizePresets.a4(landscape: true)) }
                                    Button("当前屏幕比例") {
                                        let width = canvasBounds.width > 0 ? canvasBounds.width : UIScreen.main.bounds.width
                                        let height = canvasBounds.height > 0 ? canvasBounds.height : UIScreen.main.bounds.height
                                        _ = model.applyPageSize(PageSizePresets.screen(viewportWidth: Double(width), viewportHeight: Double(height)))
                                    }
                                }
                                .disabled(note.isReadOnly)
                                .accessibilityIdentifier("page-size-menu")
                                Menu("纸张") {
                                    Button("空白") { model.applyEdit(PreviewEditSetPaper(width: note.currentPage.width, height: note.currentPage.height, paper: .blank)) }
                                    Button("横线") { model.applyEdit(PreviewEditSetPaper(width: note.currentPage.width, height: note.currentPage.height, paper: .ruled)) }
                                    Button("方格") { model.applyEdit(PreviewEditSetPaper(width: note.currentPage.width, height: note.currentPage.height, paper: .grid)) }
                                    Button("点阵") { model.applyEdit(PreviewEditSetPaper(width: note.currentPage.width, height: note.currentPage.height, paper: .dots)) }
                                }.disabled(note.isReadOnly)
                            }.padding(.trailing)
                        }
                    }.padding(.horizontal).frame(minHeight: 44)
                    if showThumbnails {
                        PageThumbnailStripView(
                            note: note,
                            revision: model.revision,
                            isReadOnly: note.isReadOnly,
                            onSelect: { pageId in
                                model.applyEdit(PreviewEditSelectPage(pageId: pageId), content: false)
                            },
                            onReorder: { sourceId, targetId in
                                _ = model.reorderPage(sourceId: sourceId, targetId: targetId)
                            }
                        )
                    }
                    if selectedImageId != nil || textBoxSession?.boxId != nil {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 12) {
                                Button("置顶") {
                                    guard let targetId = selectedImageId ?? textBoxSession?.boxId else { return }
                                    if ImageOrderSessionFacade.shared.bringToFront(notebook: note, id: targetId) {
                                        model.changed()
                                    } else {
                                        model.status = previewFailureMessage(note.lastFailure)
                                    }
                                }
                                .accessibilityIdentifier("object-bring-front")
                                .disabled(note.isReadOnly)
                                Button("置底") {
                                    guard let targetId = selectedImageId ?? textBoxSession?.boxId else { return }
                                    if ImageOrderSessionFacade.shared.sendToBack(notebook: note, id: targetId) {
                                        model.changed()
                                    } else {
                                        model.status = previewFailureMessage(note.lastFailure)
                                    }
                                }
                                .accessibilityIdentifier("object-send-back")
                                .disabled(note.isReadOnly)
                                if let imageId = selectedImageId {
                                    Button("图+") {
                                        if ImageOrderSessionFacade.shared.scaleImage(notebook: note, id: imageId, scaleFactor: 1.25) {
                                            model.changed()
                                        } else {
                                            model.status = previewFailureMessage(note.lastFailure)
                                        }
                                    }
                                    .accessibilityIdentifier("image-scale-up")
                                    .disabled(note.isReadOnly)
                                    Button("图-") {
                                        if ImageOrderSessionFacade.shared.scaleImage(notebook: note, id: imageId, scaleFactor: 0.8) {
                                            model.changed()
                                        } else {
                                            model.status = previewFailureMessage(note.lastFailure)
                                        }
                                    }
                                    .accessibilityIdentifier("image-scale-down")
                                    .disabled(note.isReadOnly)
                                    Button("旋90°") {
                                        if ImageOrderSessionFacade.shared.rotateImage(notebook: note, id: imageId, rotationDegrees: 90.0) {
                                            model.changed()
                                        } else {
                                            model.status = previewFailureMessage(note.lastFailure)
                                        }
                                    }
                                    .accessibilityIdentifier("image-rotate-90")
                                    .disabled(note.isReadOnly)
                                    Button("删图") {
                                        if ImageOrderSessionFacade.shared.deleteImage(notebook: note, id: imageId) {
                                            selectedImageId = nil
                                            model.changed()
                                        } else {
                                            model.status = previewFailureMessage(note.lastFailure)
                                        }
                                    }
                                    .accessibilityIdentifier("image-delete")
                                    .disabled(note.isReadOnly)
                                }
                            }.padding(.horizontal)
                        }.frame(minHeight: 34)
                    }
                    let pageImageCount = ImageOrderSessionFacade.shared.listImages(notebook: note).count
                    HStack(spacing: 8) {
                        Text(model.status).font(.caption).foregroundStyle(.secondary).accessibilityIdentifier("note-status")
                        if pageImageCount > 0 {
                            Text("图片 \(pageImageCount)")
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(.secondary)
                                .accessibilityIdentifier("page-image-count")
                        }
                    }
                    if let activeTextSession = textBoxSession {
                        TextBoxOverlayHost(
                            session: activeTextSession,
                            onBindView: { view in textBoxOverlayRef.view = view },
                            onCreate: { x, y, text, style, confirmed in
                                let created = TextBoxSessionFacade.shared.createTextBox(
                                    notebook: note,
                                    x: x,
                                    y: y,
                                    width: activeTextSession.width,
                                    height: activeTextSession.height,
                                    text: text,
                                    style: style.toSharedStyle(),
                                    compositionConfirmed: confirmed
                                )
                                if created != nil {
                                    model.changed()
                                } else {
                                    model.status = previewFailureMessage(note.lastFailure)
                                }
                                return created
                            },
                            onCommit: { id, text, style, confirmed in
                                let ok = TextBoxSessionFacade.shared.updateTextBox(
                                    notebook: note,
                                    id: id,
                                    text: text,
                                    style: style.toSharedStyle(),
                                    x: activeTextSession.x,
                                    y: activeTextSession.y,
                                    width: activeTextSession.width,
                                    height: activeTextSession.height,
                                    compositionConfirmed: confirmed
                                )
                                if ok {
                                    model.changed()
                                } else {
                                    model.status = previewFailureMessage(note.lastFailure)
                                }
                                return ok
                            },
                            onDelete: { id in
                                if TextBoxSessionFacade.shared.deleteTextBox(notebook: note, id: id) {
                                    model.changed()
                                } else {
                                    model.status = previewFailureMessage(note.lastFailure)
                                }
                            },
                            onCancel: {
                                textBoxSession = nil
                            },
                            onClosed: {
                                textBoxSession = nil
                            }
                        )
                        .frame(minHeight: 170, maxHeight: 220)
                        .padding(.horizontal, 12)
                    }
                    NativeInkCanvas(note: note, renderModel: model, color: activePen.argb, width: activePen.width, kind: activePen.kind, tool: tool, finger: finger, readOnly: note.isReadOnly, revision: model.revision, viewportRequest: viewportRequest, viewportRatio: viewportRatio,
                        changed: { model.changed() }, failed: { model.status = $0 },
                        editingTextBoxId: textBoxSession?.boxId,
                        editingTextBoxActive: textBoxSession != nil,
                        selectedImageId: selectedImageId,
                        imageStore: model.imageStore,
                        onTextCanvasTap: { point in handleTextCanvasTap(point, note: note) },
                        onImageSelected: { hit in
                            selectedImageId = hit?.id
                            if hit != nil { textBoxSession = nil }
                        },
                        onImageMoved: { id, dx, dy in
                            if ImageOrderSessionFacade.shared.moveImage(notebook: note, id: id, dx: dx, dy: dy) {
                                model.changed()
                            } else {
                                model.status = previewFailureMessage(note.lastFailure)
                            }
                        },
                        onZoomChanged: { zoom in
                            if abs(viewportZoom - zoom) > 0.0005 { viewportZoom = zoom }
                        },
                        onBoundsChanged: { size in
                            if canvasBounds != size { canvasBounds = size }
                        },
                        onViewportSettled: {
                            model.scheduleReadingPositionCaptureForActiveBinding()
                        },
                        inputOwner: window)
                        .id(note.documentId)
                        .padding(.horizontal, 12).padding(.bottom, 8)
                }.padding(.top, 8)
                    .onAppear { penState = penStore.load() }
            } else {
                NavigationStack {
                    List {
                        Section {
                            Button("新建笔记") {
                                searchDraft = ""
                                model.resetLibraryFiltersAndSearch()
                                window.create()
                            }
                            Button("导入备份") { importing = true }.disabled(model.transferBusy || model.exportDocument != nil)
                            NavigationLink("PDF 笔记（internal）") { PDFLibraryView(model: pdfLibrary) }
                                .accessibilityIdentifier("pdf-library-entry")
                        }
                        Section("资料库组织") {
                            HStack(spacing: 8) {
                                TextField("搜索当前范围的标题", text: $searchDraft)
                                    .textFieldStyle(.roundedBorder)
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                                    .submitLabel(.search)
                                    .onSubmit { model.setLibrarySearchQuery(searchDraft) }
                                    .accessibilityIdentifier("org-search-field")
                                Button("搜索") {
                                    model.setLibrarySearchQuery(searchDraft)
                                }
                                .buttonStyle(.bordered)
                                .accessibilityIdentifier("org-search-submit")
                                if !searchDraft.isEmpty || !model.librarySearchQuery.isEmpty {
                                    Button("清除") {
                                        searchDraft = ""
                                        model.clearLibrarySearch()
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-search-clear")
                                }
                            }
                            if model.isSearchActive && !model.searchError {
                                Text("已筛选标题：\(model.librarySearchQuery.trimmingCharacters(in: .whitespacesAndNewlines))（不含回收站）")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .accessibilityIdentifier("org-search-active-hint")
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 10) {
                                    Button(model.libraryFolderFilter == .any && !model.libraryFavoritesOnly ? "全部✓" : "全部") {
                                        model.resetLibraryFilters()
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-filter-all")
                                    Button(model.libraryFolderFilter == .rootOnly ? "未归档✓" : "未归档") {
                                        model.setLibraryFolderFilter(.rootOnly)
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-filter-unfiled")
                                    Button(model.libraryFavoritesOnly ? "收藏✓" : "收藏") {
                                        model.setLibraryFavoritesOnly(!model.libraryFavoritesOnly)
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-filter-favorites")
                                    Button(model.librarySort == .updatedDesc ? "排序：最新" : "排序：标题↑") {
                                        model.setLibrarySort(model.librarySort == .updatedDesc ? .titleAsc : .updatedDesc)
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-sort-toggle")
                                    Button(model.libraryViewMode == .list ? "视图：列表" : "视图：网格") {
                                        model.toggleLibraryViewMode()
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-view-mode-toggle")
                                    Button("新建目录") {
                                        createFolderParentId = model.libraryFolderFilter.folderId
                                        folderNameDraft = ""
                                        creatingFolder = true
                                    }
                                    .buttonStyle(.bordered)
                                    .disabled(model.transferBusy)
                                    .accessibilityIdentifier("org-create-folder")
                                }
                            }
                            if let currentFolder = model.currentFolder {
                                HStack(spacing: 8) {
                                    Button("上级") {
                                        model.setLibraryFolderFilter(currentFolder.parentId.map(LibraryFolderFilter.inFolder) ?? .any)
                                    }
                                    .buttonStyle(.bordered)
                                    .accessibilityIdentifier("org-folder-up")
                                    Text("目录：\(model.folderPath(for: currentFolder.id))")
                                        .font(.subheadline)
                                        .lineLimit(1)
                                        .accessibilityIdentifier("org-folder-breadcrumb")
                                    Spacer()
                                    Menu("管理目录") {
                                        if currentFolder.depth < PreviewStore.maxFolderDepth {
                                            Button("新建子目录") {
                                                createFolderParentId = currentFolder.id
                                                folderNameDraft = ""
                                                creatingFolder = true
                                            }
                                        }
                                        Button("重命名目录") {
                                            folderNameDraft = currentFolder.name
                                            renamingFolder = currentFolder
                                        }
                                        Button("移动目录") {
                                            movingFolder = currentFolder
                                        }
                                        Button("移入回收站（含子目录与笔记）", role: .destructive) {
                                            trashingFolder = currentFolder
                                        }
                                        Button("删除空目录", role: .destructive) {
                                            deletingFolder = currentFolder
                                        }
                                    }
                                    .disabled(model.transferBusy)
                                    .accessibilityIdentifier("org-folder-manage")
                                }
                            }
                            let childFolders: [LocalFolder] = {
                                switch model.libraryFolderFilter {
                                case .any: return model.childFolders(of: nil)
                                case .inFolder(let id): return model.childFolders(of: id)
                                case .rootOnly: return []
                                }
                            }()
                            if !childFolders.isEmpty {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(childFolders) { folder in
                                            Button("📁 \(folder.name)") {
                                                model.setLibraryFolderFilter(.inFolder(folder.id))
                                            }
                                            .buttonStyle(.bordered)
                                            .accessibilityIdentifier("org-folder-chip-\(folder.id)")
                                            .contextMenu {
                                                if folder.depth < PreviewStore.maxFolderDepth {
                                                    Button("新建子目录") {
                                                        createFolderParentId = folder.id
                                                        folderNameDraft = ""
                                                        creatingFolder = true
                                                    }
                                                }
                                                Button("重命名目录") {
                                                    folderNameDraft = folder.name
                                                    renamingFolder = folder
                                                }
                                                Button("移动目录") {
                                                    movingFolder = folder
                                                }
                                                Button("移入回收站（含子目录与笔记）", role: .destructive) {
                                                    trashingFolder = folder
                                                }
                                                Button("删除空目录", role: .destructive) {
                                                    deletingFolder = folder
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if !model.matchingSearchFolders.isEmpty {
                            Section("匹配目录") {
                                ForEach(model.matchingSearchFolders) { folder in
                                    Button {
                                        searchDraft = ""
                                        _ = model.openSearchFolderHit(folder.id)
                                    } label: {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text("📁 \(folder.name)").font(.headline)
                                            if folder.parentId != nil {
                                                Text(model.folderPath(for: folder.id))
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                    }
                                    .accessibilityIdentifier("search-folder-hit-\(folder.id)")
                                }
                            }
                        }
                        Section("本机笔记") {
                            if model.catalogError { Button("重新读取笔记") { model.refresh() } }
                            let activeNotes = model.notes.filter { !$0.trashed }
                            if model.libraryViewMode == .grid {
                                LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 10) {
                                    ForEach(activeNotes) { note in
                                        Button { window.open(note.id) } label: {
                                            VStack(alignment: .leading, spacing: 4) {
                                                HStack(spacing: 4) {
                                                    if note.favorite {
                                                        Text("★").foregroundStyle(.orange)
                                                    }
                                                    Text(note.title).font(.headline).lineLimit(2)
                                                }
                                                Text(note.date, style: .date).font(.caption).foregroundStyle(.secondary)
                                                if model.libraryFolderFilter == .any,
                                                   let folderName = model.folderName(for: note.folderId) {
                                                    Text(folderName).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                                                }
                                            }
                                            .frame(maxWidth: .infinity, minHeight: 76, alignment: .topLeading)
                                            .padding(10)
                                            .background(Color(white: 0.96))
                                            .clipShape(RoundedRectangle(cornerRadius: 8))
                                        }
                                        .buttonStyle(.plain)
                                        .accessibilityIdentifier("note-grid-card-\(note.id)")
                                        .contextMenu {
                                            Button(note.favorite ? "取消收藏" : "收藏") {
                                                model.setFavorite(noteId: note.id, favorite: !note.favorite)
                                            }
                                            Button("移动到目录") {
                                                movingNote = note
                                            }
                                            if note.version != nil {
                                                Button("恢复上一版") { model.changeLibrary(.previous, note) }
                                                Button("移入回收站", role: .destructive) { model.changeLibrary(.trash, note) }
                                            }
                                        }
                                    }
                                }
                                .accessibilityIdentifier("library-grid-container")
                            } else {
                                ForEach(activeNotes) { note in
                                    Button { window.open(note.id) } label: {
                                        VStack(alignment: .leading, spacing: 2) {
                                            HStack(spacing: 4) {
                                                if note.favorite {
                                                    Text("★").foregroundStyle(.orange)
                                                }
                                                Text(note.title).font(.headline)
                                            }
                                            HStack(spacing: 6) {
                                                Text(note.date, style: .date).font(.caption).foregroundStyle(.secondary)
                                                if model.libraryFolderFilter == .any,
                                                   let folderName = model.folderName(for: note.folderId) {
                                                    Text("· \(folderName)").font(.caption).foregroundStyle(.secondary)
                                                }
                                            }
                                        }
                                    }
                                    .accessibilityIdentifier("note-row-\(note.id)")
                                    .contextMenu {
                                        Button(note.favorite ? "取消收藏" : "收藏") {
                                            model.setFavorite(noteId: note.id, favorite: !note.favorite)
                                        }
                                        Button("移动到目录") {
                                            movingNote = note
                                        }
                                        if note.version != nil {
                                            Button("恢复上一版") { model.changeLibrary(.previous, note) }
                                            Button("移入回收站", role: .destructive) { model.changeLibrary(.trash, note) }
                                        }
                                    }
                                }
                            }
                            if activeNotes.isEmpty {
                                Text(model.emptyLibraryMessage)
                                    .foregroundStyle(.secondary)
                                    .accessibilityIdentifier("library-empty-message")
                            }
                        }
                        if !model.trashedFolderGroups.isEmpty || model.notes.contains(where: { $0.trashed }) {
                            Section("回收站") {
                                Button("清空回收站", role: .destructive) {
                                    model.inspectTrashPurge { snapshot in
                                        pendingTrashPurge = snapshot
                                    }
                                }
                                .accessibilityIdentifier("trash-empty-button")
                                ForEach(model.trashedFolderGroups) { group in
                                    Button("恢复目录：\(group.rootFolder.name)（\(group.folders.count) 目录 · \(group.documentIds.count) 笔记）") {
                                        restoringFolderGroup = group
                                    }
                                    .accessibilityIdentifier("trash-folder-group-\(group.id)")
                                }
                                ForEach(model.notes.filter { $0.trashed }) { note in
                                    Button("恢复 · " + note.title) { model.changeLibrary(.recover, note) }
                                }
                            }
                        }
                        if !model.status.isEmpty { Text(model.status).font(.caption) }
                    }
                    .navigationTitle("NoteCore")
                    .refreshable { model.refresh() }
                    .onChange(of: model.librarySearchQuery) { _, next in
                        if searchDraft != next { searchDraft = next }
                    }
                }
            }
        }
        .alert("笔记名称", isPresented: $renaming) {
            TextField("名称", text: $title)
            Button("取消", role: .cancel) { }
            Button("完成") { model.applyEdit(PreviewEditRename(title: title)) }
        }
        .alert("删除当前页？", isPresented: $deletingPage) {
            Button("取消", role: .cancel) { }
            Button("删除", role: .destructive) { model.applyEdit(PreviewEditDeletePage.shared) }
        } message: { Text("最后一页将清空。可以撤销恢复；关闭笔记后不保留撤销记录。") }
        .alert("跳转到页码", isPresented: $jumpingPage) {
            TextField("页码", text: $jumpPageText)
                .keyboardType(.numberPad)
                .accessibilityIdentifier("page-jump-input")
            Button("取消", role: .cancel) { }
            Button("跳转") { _ = model.jumpToPage(input: jumpPageText) }
        } message: {
            if let note = window.current {
                Text("请输入 1–\(note.pageCount) 的页码")
            }
        }
        .alert(createFolderParentId == nil ? "新建目录" : "新建子目录", isPresented: $creatingFolder) {
            TextField("目录名称", text: $folderNameDraft)
            Button("取消", role: .cancel) { }
            Button("创建") {
                model.createFolder(name: folderNameDraft, parentId: createFolderParentId)
            }
        }
        .alert("重命名目录", isPresented: Binding(
            get: { renamingFolder != nil },
            set: { if !$0 { renamingFolder = nil } }
        )) {
            TextField("目录名称", text: $folderNameDraft)
            Button("取消", role: .cancel) { renamingFolder = nil }
            Button("完成") {
                if let folder = renamingFolder {
                    model.renameFolder(id: folder.id, name: folderNameDraft)
                }
                renamingFolder = nil
            }
        }
        .alert("删除空目录？", isPresented: Binding(
            get: { deletingFolder != nil },
            set: { if !$0 { deletingFolder = nil } }
        )) {
            Button("取消", role: .cancel) { deletingFolder = nil }
            Button("删除", role: .destructive) {
                if let folder = deletingFolder {
                    model.deleteEmptyFolder(id: folder.id)
                }
                deletingFolder = nil
            }
        } message: {
            if let folder = deletingFolder {
                Text("仅支持删除不含子目录和笔记（含回收站）的空目录「\(folder.name)」。")
            }
        }
        .alert("移入回收站？", isPresented: Binding(
            get: { trashingFolder != nil },
            set: { if !$0 { trashingFolder = nil } }
        )) {
            Button("取消", role: .cancel) { trashingFolder = nil }
            Button("移入回收站", role: .destructive) {
                if let folder = trashingFolder {
                    model.trashFolderTree(id: folder.id)
                }
                trashingFolder = nil
            }
        } message: {
            if let folder = trashingFolder {
                Text("将「\(folder.name)」及其全部子目录与活动笔记整树移入回收站，可在回收站整体恢复；正文与备份均保留。")
            }
        }
        .alert("整体恢复目录？", isPresented: Binding(
            get: { restoringFolderGroup != nil },
            set: { if !$0 { restoringFolderGroup = nil } }
        )) {
            Button("取消", role: .cancel) { restoringFolderGroup = nil }
            Button("整体恢复") {
                if let group = restoringFolderGroup {
                    model.restoreFolderTree(rootFolderId: group.rootFolder.id)
                }
                restoringFolderGroup = nil
            }
        } message: {
            if let group = restoringFolderGroup {
                Text("将恢复「\(group.rootFolder.name)」（共 \(group.folders.count) 个目录、\(group.documentIds.count) 篇笔记）；若原上级目录已不在，将恢复到根目录。")
            }
        }
        .alert("清空回收站", isPresented: Binding(
            get: { pendingTrashPurge != nil },
            set: { if !$0 { pendingTrashPurge = nil } }
        )) {
            Button("取消", role: .cancel) { pendingTrashPurge = nil }
            Button("确认永久清空", role: .destructive) {
                if let snapshot = pendingTrashPurge {
                    model.purgeTrash(expectedSnapshotToken: snapshot.snapshotToken)
                }
                pendingTrashPurge = nil
            }
        } message: {
            if let snapshot = pendingTrashPurge {
                Text(model.trashPurgeImpactMessage(for: snapshot))
            }
        }
        .sheet(item: $movingFolder) { folder in
            NavigationStack {
                List {
                    Button {
                        model.moveFolder(id: folder.id, parentId: nil)
                        movingFolder = nil
                    } label: {
                        Text(folder.parentId == nil ? "根目录（当前）" : "根目录")
                    }
                    ForEach(model.moveTargetsForFolder(folder.id)) { target in
                        Button {
                            model.moveFolder(id: folder.id, parentId: target.id)
                            movingFolder = nil
                        } label: {
                            Text(model.folderPath(for: target.id) + (folder.parentId == target.id ? "（当前）" : ""))
                        }
                    }
                }
                .navigationTitle("移动目录「\(folder.name)」")
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") { movingFolder = nil }
                    }
                }
            }
        }
        .sheet(item: $movingNote) { note in
            NavigationStack {
                List {
                    Button {
                        model.moveDocumentToFolder(noteId: note.id, folderId: nil)
                        movingNote = nil
                    } label: {
                        Text(note.folderId == nil ? "根目录（未归档 · 当前）" : "根目录（未归档）")
                    }
                    ForEach(model.folders) { target in
                        Button {
                            model.moveDocumentToFolder(noteId: note.id, folderId: target.id)
                            movingNote = nil
                        } label: {
                            Text(model.folderPath(for: target.id) + (note.folderId == target.id ? "（当前）" : ""))
                        }
                    }
                }
                .navigationTitle("移动「\(note.title)」到目录")
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") { movingNote = nil }
                    }
                }
            }
        }
        .sheet(isPresented: $showSharedPDFSheet) {
            NavigationStack {
                PDFLibraryView(model: pdfLibrary)
                    .toolbar {
                        ToolbarItem(placement: .navigationBarLeading) {
                            Button("完成") { showSharedPDFSheet = false }
                                .accessibilityIdentifier("shared-pdf-done")
                        }
                    }
            }
        }
        .onOpenURL { url in
            if window.current != nil {
                window.cancelInput()
                _ = model.save()
            }
            showSharedPDFSheet = true
            _ = pdfLibrary.importSharedPDF(url)
        }
        .sheet(isPresented: $pickingImageFromFiles) {
            SystemImageDocumentPicker(
                onPick: { url in
                    pickingImageFromFiles = false
                    guard let target = imagePickerTargetNote else { return }
                    imagePickerTargetNote = nil
                    if case .success(let inserted) = model.insertImage(from: url, targetNote: target) {
                        selectedImageId = inserted.id
                        tool = .image
                    }
                },
                onCancel: {
                    pickingImageFromFiles = false
                    imagePickerTargetNote = nil
                    model.status = "已取消插入图片，原笔记未更改"
                }
            )
        }
        .sheet(isPresented: $pickingImageFromPhotos) {
            SystemPhotoLibraryPicker(
                maxBytes: model.imageStore.maxBytes,
                onResult: { result in
                    pickingImageFromPhotos = false
                    guard let target = imagePickerTargetNote else { return }
                    imagePickerTargetNote = nil
                    switch result {
                    case .success(let data):
                        if case .success(let inserted) = model.insertImageData(data, targetNote: target) {
                            selectedImageId = inserted.id
                            tool = .image
                        }
                    case .failure(let error):
                        model.status = error.localizedDescription
                    }
                },
                onCancel: {
                    pickingImageFromPhotos = false
                    imagePickerTargetNote = nil
                    model.status = "已取消插入图片，原笔记未更改"
                }
            )
        }
        .onAppear { window.appear() }
        .onDisappear { window.disappear() }
        .onChange(of: model.exportDocument != nil) { _, ready in
            if ready && window.ownsExport { exportingRequest = window.exportRequest; exporting = true }
        }
        .fileExporter(isPresented: $exporting, document: model.exportDocument, contentType: .data,
            defaultFilename: "NoteCore-backup.ncp") { result in
                guard let ticket = exportAtRender, window.isExportRequest(ticket) else { return }
                window.finishExport(request: ticket)
                switch result {
                case .success: model.status = "备份已导出"
                case .failure: model.status = "导出未完成，请重试"
                }
            }
        .onChange(of: exporting) { _, showing in if !showing, let ticket = exportAtRender { window.finishExport(request: ticket) } }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
            switch result {
            case .success(let url): window.importCopy(url)
            case .failure: model.status = "导入未完成，已有笔记未更改"
            }
        }
    }
}

func inkColor(_ value: Int32) -> UIColor {
    let color = UInt32(bitPattern: value)
    return UIColor(red: CGFloat((color >> 16) & 255) / 255, green: CGFloat((color >> 8) & 255) / 255,
        blue: CGFloat(color & 255) / 255, alpha: CGFloat((color >> 24) & 255) / 255)
}
