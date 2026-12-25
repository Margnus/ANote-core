import SwiftUI
import UIKit
import NoteCanvasPrototype

func previewFailureMessage(_ failure: PreviewSessionFailure?) -> String {
    switch failure?.kind {
    case .closed: return "此会话已关闭，请重新打开笔记"
    case .pendingStroke: return "上一笔尚未提交，请先重试保存"
    case .activeStroke: return "请先完成当前笔画"
    case .invalidArgument: return "操作参数无效，请检查后重试"
    case .missingPage: return "页面不存在"
    case .capacity: return "此预览已达到笔迹容量"
    case .identityExhausted: return "此会话编号已耗尽，请保留笔记并导出备份"
    case .historyEmpty: return "没有可撤销或重做的操作"
    case .documentRejected:
        switch failure?.documentReason {
        case .journalCapacity, .historyCapacity, .liveByteCapacity, .identityCapacity, .objectCapacity, .pageCapacity:
            return "当前预览已达到编辑容量，请保留笔记并导出备份"
        default: return "操作未完成，原内容仍保留，请重试"
        }
    case .noActiveStroke: return "没有进行中的笔画"
    case .invalidInput: return "输入数据无效"
    case .inputBatchCapacity: return "输入批次超限"
    case .readOnly: return "阅读模式不能修改笔记"
    default: return "当前操作无法完成"
    }
}

/** Preview tool routing: pen strokes, whole-stroke eraser gestures, lasso selection, text boxes, or image selection/move. */
enum InkTool { case pen, eraser, lasso, text, image }

struct NativeInkCanvas: UIViewRepresentable {
    let note: PagedPreviewNotebook
    let renderModel: PreviewModel
    let color: Int32
    let width: Double
    let kind: BrushKind
    let tool: InkTool
    let finger: Bool
    let readOnly: Bool
    let revision: Int64
    let viewportRequest: Int
    let viewportRatio: Double
    let changed: () -> Void
    let failed: (String) -> Void
    var editingTextBoxId: String? = nil
    var editingTextBoxActive: Bool = false
    var selectedImageId: String? = nil
    var imageStore: ImageResourceStore? = nil
    var onTextCanvasTap: ((CGPoint) -> Void)? = nil
    var onImageSelected: ((ImageBoxViewModel?) -> Void)? = nil
    var onImageMoved: ((String, Double, Double) -> Void)? = nil
    var onZoomChanged: ((Double) -> Void)? = nil
    var onBoundsChanged: ((CGSize) -> Void)? = nil
    var onViewportSettled: (() -> Void)? = nil
    var inputOwner: PreviewWindowState? = nil
    func makeUIView(context: Context) -> InkUIView {
        let view = InkUIView(note: note); view.renderModel = renderModel
        view.inputWindow = inputOwner
        view.editingTextBoxId = editingTextBoxId
        view.editingTextBoxActive = editingTextBoxActive
        view.selectedImageId = selectedImageId
        view.imageStore = imageStore
        view.onTextCanvasTap = onTextCanvasTap
        view.onImageSelected = onImageSelected
        view.onImageMoved = onImageMoved
        view.onZoomChanged = onZoomChanged
        view.onBoundsChanged = onBoundsChanged
        view.onViewportGestureSettled = onViewportSettled
        view.onViewportReady = { [weak renderModel, weak view] newSize, oldSize in
            guard let renderModel, let view, renderModel.current === view.note,
                  newSize.width > 0, newSize.height > 0 else { return }
            if let restored = renderModel.tryRestoreReadingPosition(note: view.note, viewport: view.viewport) {
                if restored {
                    view.syncAfterReadingPositionRestore()
                    renderModel.revision = view.note.changeVersion
                }
            } else if oldSize.width > 0, oldSize.height > 0,
                      renderModel.isReadingPositionRestoreSettled(view.note.documentId) {
                renderModel.scheduleReadingPositionCapture(note: view.note, viewport: view.viewport)
            }
        }
        renderModel.prepareReadingPositionRestoreForNewView(note.documentId)
        renderModel.bindReadingPositionProvider(identity: view.surfaceIdentity, note: note, viewport: view.viewport) { [weak renderModel, weak view] in
            guard let renderModel, let view, renderModel.current === view.note,
                  view.bounds.width > 0, view.bounds.height > 0 else { return }
            if renderModel.tryRestoreReadingPosition(note: view.note, viewport: view.viewport) == true {
                view.syncAfterReadingPositionRestore()
                renderModel.revision = view.note.changeVersion
            }
        }
        inputOwner?.bindInput(view)
        view.lastViewportRequest = viewportRequest; return view
    }
    func updateUIView(_ view: InkUIView, context: Context) {
        view.inputWindow = inputOwner
        view.editingTextBoxId = editingTextBoxId
        view.editingTextBoxActive = editingTextBoxActive
        view.selectedImageId = selectedImageId
        view.imageStore = imageStore
        view.onTextCanvasTap = onTextCanvasTap
        view.onImageSelected = onImageSelected
        view.onImageMoved = onImageMoved
        view.onZoomChanged = onZoomChanged
        view.onBoundsChanged = onBoundsChanged
        view.onViewportGestureSettled = onViewportSettled
        inputOwner?.bindInput(view)
        if (!note.hasActiveStroke && view.hasInk) || readOnly || editingTextBoxActive || view.fingerDrawing != finger || view.penColor != color || view.penWidth != width || view.penKind != kind || view.tool != tool { view.cancelInk() }
        view.refreshPage()
        view.penColor = color; view.penWidth = width; view.penKind = kind; view.fingerDrawing = finger; view.tool = tool
        if view.lastViewportRequest != viewportRequest {
            view.cancelInk(); view.lastViewportRequest = viewportRequest
            if viewportRatio == 0 { view.viewport.reset() }
            else { view.viewport.gesture(oldX: view.bounds.midX, oldY: view.bounds.midY, newX: view.bounds.midX, newY: view.bounds.midY, ratio: viewportRatio) }
            view.notifyViewportZoom()
            onViewportSettled?()
        }
        view.changed = changed; view.failed = failed; view.setNeedsDisplay()
    }
    static func dismantleUIView(_ view: InkUIView, coordinator: ()) {
        view.cancelInk()
        view.renderModel?.unbindReadingPositionProvider(identity: view.surfaceIdentity, note: view.note, captureDeferred: true)
        view.renderModel?.detachInk(surface: view.surfaceIdentity)
    }
}

/// Native consumer of an admitted brush contour plan.
final class NativeBrushRenderer {
    private let path: CGPath
    private let color: CGColor

    final class ActivePressurePath {
        private var prefix = CGMutablePath()
        private var sealed: [BrushPathPlan] = []
        private var frame: [BrushPathPlan]?
        private var renderer: NativeBrushRenderer?
        private(set) var tailConversions = 0
        var sealedConversions: Int { sealed.count }
        var hasFrame: Bool { frame != nil }

        func update(_ plans: [BrushPathPlan]?, sealedCount: Int) -> NativeBrushRenderer? {
            guard let plans else { clear(); return nil }
            if let frame, frame.count == plans.count, plans.indices.allSatisfy({ frame[$0] === plans[$0] }) {
                return renderer
            }
            let source = plans[0].argb
            if sealed.count > sealedCount || sealed.indices.contains(where: { sealed[$0] !== plans[$0] }) { clear() }
            for segment in sealed.count..<sealedCount {
                NativeBrushRenderer.append(plans[segment], to: prefix, source: source)
                sealed.append(plans[segment])
            }
            let combined = CGMutablePath()
            combined.addPath(prefix)
            for segment in sealed.count..<plans.count {
                NativeBrushRenderer.append(plans[segment], to: combined, source: source)
                tailConversions += 1
            }
            renderer = NativeBrushRenderer(outline: combined, source: source)
            frame = plans
            return renderer
        }

        func clear() {
            prefix = CGMutablePath(); sealed.removeAll(); frame = nil; renderer = nil; tailConversions = 0
        }
    }

    convenience init(plan: BrushPathPlan) { self.init(plans: [plan]) }
    convenience init(plans: [BrushPathPlan]) {
        let source = plans[0].argb
        let outline = CGMutablePath()
        for plan in plans { Self.append(plan, to: outline, source: source) }
        self.init(outline: outline, source: source)
    }
    private static func append(_ plan: BrushPathPlan, to outline: CGMutablePath, source: Int32) {
        precondition(plan.fillRule == .nonZero && plan.blendMode == .sourceOver && plan.argb == source)
        for contour in 0..<Int(plan.contourCount) {
            let start = plan.contourStart(contour: Int32(contour)), end = plan.contourEnd(contour: Int32(contour))
            outline.move(to: CGPoint(x: plan.x(vertex: start), y: plan.y(vertex: start)))
            for vertex in Int(start + 1)..<Int(end) {
                outline.addLine(to: CGPoint(x: plan.x(vertex: Int32(vertex)), y: plan.y(vertex: Int32(vertex))))
            }
            outline.closeSubpath()
        }
    }
    private init(outline: CGMutablePath, source: Int32) {
        path = outline.copy()!
        let argb = UInt32(bitPattern: source)
        color = UIColor(red: CGFloat((argb >> 16) & 255) / 255, green: CGFloat((argb >> 8) & 255) / 255,
                        blue: CGFloat(argb & 255) / 255, alpha: CGFloat(argb >> 24) / 255).cgColor
    }
    /// The plan is already in context-local target pixels. Preserve the caller's graphics state AND current path.
    func draw(in context: CGContext) {
        let previousPath = context.path
        context.saveGState()
        defer {
            context.restoreGState(); context.beginPath()
            if let previousPath = previousPath { context.addPath(previousPath) }
        }
        context.beginPath(); context.setBlendMode(.normal); context.setAlpha(1)
        context.setFillColor(color); context.addPath(path); context.fillPath(using: .winding)
    }
}

final class InkUIView: UIView {
    let note: PagedPreviewNotebook
    weak var renderModel: PreviewModel?
    weak var inputWindow: PreviewWindowState?
    let surfaceIdentity = UUID()
    var changed: () -> Void = { }
    var failed: (String) -> Void = { _ in }
    var editingTextBoxId: String?
    var editingTextBoxActive = false
    var selectedImageId: String?
    var imageStore: ImageResourceStore?
    var onTextCanvasTap: ((CGPoint) -> Void)?
    var onImageSelected: ((ImageBoxViewModel?) -> Void)?
    var onImageMoved: ((String, Double, Double) -> Void)?
    var onZoomChanged: ((Double) -> Void)?
    var onBoundsChanged: ((CGSize) -> Void)?
    var onViewportReady: ((CGSize, CGSize) -> Void)?
    var onViewportGestureSettled: (() -> Void)?
    var penColor: Int32 = Int32(bitPattern: 0xff253247)
    var penWidth: Double = 2.5
    var penKind: BrushKind = .monoline
    var tool: InkTool = .pen
    var eraserRadius: Double = 8.0
    private var toolTouch: UITouch?
    private var textTapTouch: UITouch?
    private var textTapPoint: CGPoint?
    private var imageTouch: UITouch?
    private var imageDragTarget: ImageBoxViewModel?
    private var imageDragStart: CGPoint?
    private var imageDragCurrent: CGPoint?
    private var imageMoved = false
    // Same point ceiling as shared EraserRules/LassoRules, before native retention.
    private let maxToolPathPoints = 4096
    private var eraserPoints: [CGPoint] = []
    private var eraserPath: UIBezierPath?
    private var lassoPolygon: [CGPoint] = []
    private var lassoPath: UIBezierPath?
    private var lassoDragStart: CGPoint?
    private var lassoDragCurrent: CGPoint?
    var fingerDrawing = true
    private var active: UITouch?
    private var inputOperation: String?
    private var ownsInput: Bool { inputOperation != nil && inputOperation == note.activeInputOperationId }
    var hasInk: Bool { active != nil && ownsInput }
    private var path: UIBezierPath?
    private let pressurePreview = ControlledActivePressurePreview()
    private let pressurePath = NativeBrushRenderer.ActivePressurePath()
    var pressurePathConversions: (sealed: Int, tail: Int) { (pressurePath.sealedConversions, pressurePath.tailConversions) }
    private func clearPressurePreview() {
        pressurePreview.clear()
        pressurePath.clear()
    }
    private struct CachedStroke {
        let path: UIBezierPath
        let color: UIColor
        let width: CGFloat
        let transform: CGAffineTransform
        let dot: CGPoint?
    }
    private enum CachedObject {
        case stroke(CachedStroke)
        case pressure(NativeBrushRenderer)
        case mixed(SceneObject)
    }
    private var cached: [CachedObject] = []
    private var cachedStrokesById: [String: CachedStroke] = [:]
    private var cachedPage = ""
    private var configuredPage = ""
    private var cachedVersion: Int64 = -1
    private var oldBounds: CGRect = .zero
    let viewport = PreviewViewport()
    var lastViewportRequest = 0
    private var scale: CGFloat { viewport.scale }
    private var offsetX: CGFloat { viewport.offsetX }
    private var offsetY: CGFloat { viewport.offsetY }
    private var navigating = false
    private var viewportGestureMoved = false
    private var navTouches = Set<UITouch>()
    private var navCenter = CGPoint.zero
    private var navSpan: CGFloat = 0
    private var suppressSequence = false
    private func fingers(_ event: UIEvent?, excluding: Set<UITouch> = []) -> [UITouch] {
        Array((event?.allTouches ?? []).filter { $0.type == .direct && !excluding.contains($0) && $0.phase != .ended && $0.phase != .cancelled }).prefix(2).map { $0 }
    }
    private func readOnlyTouches(_ event: UIEvent?, excluding: Set<UITouch> = []) -> [UITouch] {
        Array((event?.allTouches ?? []).filter { ($0.type == .direct || $0.type == .pencil) && !excluding.contains($0) && $0.phase != .ended && $0.phase != .cancelled }).prefix(2).map { $0 }
    }
    func notifyViewportZoom() {
        onZoomChanged?(viewport.zoom)
    }
    private func navigate(_ fingers: [UITouch], moving: Bool) {
        guard !fingers.isEmpty else { navTouches = []; return }
        let points = fingers.map { $0.location(in: self) }
        let center = CGPoint(x: points.reduce(0) { $0 + $1.x } / CGFloat(points.count), y: points.reduce(0) { $0 + $1.y } / CGFloat(points.count))
        let span = points.count == 2 ? hypot(points[0].x - points[1].x, points[0].y - points[1].y) : 0
        let ids = Set(fingers)
        if moving && ids == navTouches {
            viewport.gesture(oldX: navCenter.x, oldY: navCenter.y, newX: center.x, newY: center.y, ratio: span > 1 && navSpan > 1 ? span / navSpan : 1)
            viewportGestureMoved = true
            notifyViewportZoom()
        }
        navTouches = ids; navCenter = center; navSpan = span; setNeedsDisplay()
    }
    init(note: PagedPreviewNotebook) {
        self.note = note; super.init(frame: .zero)
        isMultipleTouchEnabled = true; backgroundColor = UIColor(red: 0.93, green: 0.95, blue: 0.97, alpha: 1)
        isAccessibilityElement = true; accessibilityLabel = "手写画布"; accessibilityIdentifier = "note-canvas"
    }
    func refreshPage() {
        let page = note.currentPage
        if configuredPage != page.id.value || viewport.pageWidth != page.width || viewport.pageHeight != page.height {
            cancelInk(); viewport.configurePage(width: page.width, height: page.height); viewport.reset()
            configuredPage = page.id.value
            notifyViewportZoom()
        }
        accessibilityValue = "\(note.strokeCount)笔"
    }
    func syncAfterReadingPositionRestore() {
        let page = note.currentPage
        configuredPage = page.id.value
        accessibilityValue = "\(note.strokeCount)笔"
        notifyViewportZoom()
        setNeedsDisplay()
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }
    override func layoutSubviews() {
        super.layoutSubviews()
        let previousBounds = oldBounds
        if oldBounds != .zero && oldBounds != bounds { cancelInk() }
        oldBounds = bounds; refreshPage(); viewport.resize(width: bounds.width, height: bounds.height)
        if bounds.width > 0 && bounds.height > 0 {
            onBoundsChanged?(bounds.size)
            if previousBounds.size != bounds.size {
                onViewportReady?(bounds.size, previousBounds.size)
            }
        }
        notifyViewportZoom()
    }
    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window == nil { renderModel?.detachInk(surface: surfaceIdentity) }
    }
    override func draw(_ rect: CGRect) {
        if pressurePath.hasFrame && !ownsInput { clearPressurePreview() }
        guard let c = UIGraphicsGetCurrentContext(), scale > 0 else { return }
        c.saveGState(); c.translateBy(x: offsetX, y: offsetY); c.scaleBy(x: scale, y: scale)
        let page = note.currentPage
        let paper = CGRect(x: 0, y: 0, width: page.width, height: page.height)
        UIColor.white.setFill(); c.fill(paper); c.clip(to: paper)
        c.setStrokeColor(UIColor(white: 0.92, alpha: 1).cgColor); c.setLineWidth(1)
        // Bound guide geometry even for a maximum-size imported page.
        let spacing = max(24.0, max(page.width, page.height) / 80.0)
        if page.paper == .ruled || page.paper == .grid {
            for y in stride(from: spacing, to: page.height, by: spacing) {
                c.move(to: CGPoint(x: 0, y: y)); c.addLine(to: CGPoint(x: page.width, y: y))
            }
        }
        if page.paper == .grid {
            for x in stride(from: spacing, to: page.width, by: spacing) {
                c.move(to: CGPoint(x: x, y: 0)); c.addLine(to: CGPoint(x: x, y: page.height))
            }
        }
        c.strokePath()
        if page.paper == .dots {
            c.setFillColor(UIColor(white: 0.92, alpha: 1).cgColor)
            for x in stride(from: spacing, to: page.width, by: spacing) {
                for y in stride(from: spacing, to: page.height, by: spacing) {
                    c.fillEllipse(in: CGRect(x: x - 0.8, y: y - 0.8, width: 1.6, height: 1.6))
                }
            }
        }
        let textBoxes = TextBoxSessionFacade.shared.listTextBoxes(
            notebook: note,
            availableFonts: Set<String>(),
            fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT
        )
        let images = ImageOrderSessionFacade.shared.listImages(notebook: note)
        let hasMixedOverlays = !note.isMixedMemoryPreview && (!textBoxes.isEmpty || !images.isEmpty)
        let committedFrameDrawn = hasMixedOverlays ? false : (renderModel?.drawCommittedInk(c, note: note, view: self) ?? false)
        let stagedPressure = ControlledMixedToolSession.shared.requiresStagedPressure(note: note)
        if stagedPressure && !cached.isEmpty { cached.removeAll(); cachedStrokesById.removeAll(); cachedVersion = -1 }
        if !committedFrameDrawn && !stagedPressure {
            if cachedVersion != note.changeVersion || cachedPage != page.id.value {
                func cacheStroke(_ stroke: StrokeObject) -> CachedStroke {
                    let samples = stroke.samples, m = stroke.transform
                    let p = UIBezierPath(); p.lineCapStyle = .round; p.lineJoinStyle = .round
                    let start = CGPoint(x: samples.x(index: 0), y: samples.y(index: 0))
                    p.move(to: start)
                    var moved = false
                    for point in 1..<samples.size {
                        let next = CGPoint(x: samples.x(index: point), y: samples.y(index: point))
                        p.addLine(to: next); moved = moved || next != start
                    }
                    return CachedStroke(path: p, color: inkColor(BrushDisplayRules.shared.displayArgb(brush: stroke.brush)), width: stroke.brush.width,
                        transform: CGAffineTransform(a: m.a, b: m.b, c: m.c, d: m.d, tx: m.tx, ty: m.ty), dot: moved ? nil : start)
                }
                cachedStrokesById.removeAll(keepingCapacity: true)
                if note.isMixedMemoryPreview {
                    cached.removeAll(keepingCapacity: true)
                    note.forEachVisibleObject { [self] object in
                        if let stroke = object as? StrokeObject {
                            if stroke.brush.kind == .pressure {
                                if let plans = ControlledMixedToolSession.shared.committedPressurePlans(stroke: stroke) {
                                    cached.append(.pressure(NativeBrushRenderer(plans: plans)))
                                }
                            } else {
                                let cs = cacheStroke(stroke)
                                cachedStrokesById[stroke.id.value] = cs
                                cached.append(.stroke(cs))
                            }
                        } else { cached.append(.mixed(object)) }
                    }
                } else {
                    cached = (0..<note.strokeCount).map { idx in
                        let stroke = note.stroke(index: idx)
                        let cs = cacheStroke(stroke)
                        cachedStrokesById[stroke.id.value] = cs
                        return .stroke(cs)
                    }
                }
                cachedVersion = note.changeVersion; cachedPage = page.id.value
                accessibilityValue = "\(note.strokeCount)笔"
            }
            if hasMixedOverlays {
                drawMixedScene(textBoxes: textBoxes, images: images, in: c)
            } else {
                for object in cached {
                    guard case .stroke(let stroke) = object else {
                        if case .mixed(let mixed) = object { renderModel?.drawMixedFallback(mixed, in: c, note: note) }
                        if case .pressure(let renderer) = object { renderer.draw(in: c) }
                        continue
                    }
                    drawCachedStroke(stroke, in: c)
                }
            }
        }
        if committedFrameDrawn {
            renderModel?.drawCommittedAppends(in: c)
        } else if !hasMixedOverlays && note.isMixedMemoryPreview && (!textBoxes.isEmpty || !images.isEmpty) {
            drawMixedScene(textBoxes: textBoxes, images: images, in: c)
        }
        if ownsInput, let path = path {
            if penKind == .pressure {
                let frame = pressurePreview.update(note: note)
                pressurePath.update(frame?.plans, sealedCount: Int(frame?.sealedSegmentCount ?? 0))?.draw(in: c)
            } else {
                inkColor(BrushDisplayRules.shared.displayArgb(brush: BrushSpec(kind: penKind, algorithmVersion: 1, width: penWidth, argb: penColor))).setStroke(); path.lineWidth = penWidth; path.stroke()
            }
        }
        if let eraserPath = eraserPath {
            UIColor(white: 0.53, alpha: 0.4).setStroke()
            eraserPath.lineWidth = eraserRadius * 2; eraserPath.lineCapStyle = .round; eraserPath.lineJoinStyle = .round
            eraserPath.stroke()
        }
        if let lassoPath = lassoPath {
            UIColor(red: 0.21, green: 0.41, blue: 0.75, alpha: 1).setStroke()
            lassoPath.lineWidth = 1.5 / scale; lassoPath.setLineDash([6, 6], count: 2, phase: 0); lassoPath.stroke()
        }
        if let b = selectionBounds() {
            let dx = (lassoDragCurrent?.x ?? 0) - (lassoDragStart?.x ?? 0)
            let dy = (lassoDragCurrent?.y ?? 0) - (lassoDragStart?.y ?? 0)
            let border = UIBezierPath(rect: CGRect(x: b.minX + dx, y: b.minY + dy, width: b.width, height: b.height))
            UIColor(red: 0.21, green: 0.41, blue: 0.75, alpha: 1).setStroke()
            border.lineWidth = 1.5 / scale; border.setLineDash([8, 6], count: 2, phase: 0); border.stroke()
        }
        c.restoreGState()
        if !committedFrameDrawn && stagedPressure {
            ("页面尚未显示，可缩小视口重试" as NSString).draw(at: CGPoint(x: 16, y: 16), withAttributes: [
                .font: UIFont.preferredFont(forTextStyle: .footnote),
                .foregroundColor: UIColor.darkGray,
            ])
        }
    }
    private struct RealSample { let point: CGPoint; let pressure: Float; let time: Int64 }
    private enum RealBatch {
        case ready([RealSample])
        case refused(String)
    }
    /// UIKit's coalesced array includes a copy of the main touch. Copy values immediately;
    /// never append the main touch again, retain auxiliary UITouchs or ingest predictions.
    private func realSamples(_ touch: UITouch, event: UIEvent?, phase: PointerPhase) -> RealBatch {
        let auxiliary = event?.coalescedTouches(for: touch)
        let touches = auxiliary?.isEmpty == false ? auxiliary! : [touch]
        guard touches.count <= Int(note.inputBatchLimit) else { return .refused("输入批次超限") }
        if let refusal = note.prepareRealBatch(phase: phase, count: Int32(touches.count)) {
            return .refused(previewFailureMessage(refusal.failure))
        }
        let transform = (scale: scale, x: offsetX, y: offsetY)
        guard transform.scale.isFinite, transform.scale > 0 else { return .refused("画布当前无法接收输入") }
        var samples: [RealSample] = []; samples.reserveCapacity(touches.count)
        for item in touches {
            let raw = item.location(in: self)
            let point = CGPoint(x: (raw.x - transform.x) / transform.scale, y: (raw.y - transform.y) / transform.scale)
            let seconds = item.timestamp, micros = seconds * 1_000_000
            let force = item.force, maximum = item.maximumPossibleForce
            // Double(Int64.max) rounds UP to 2^63. Strict '<' prevents a trapping conversion.
            guard point.x.isFinite, point.y.isFinite, abs(point.x) <= 1e9, abs(point.y) <= 1e9,
                  seconds.isFinite, seconds >= 0, micros.isFinite, micros < Double(Int64.max),
                  force.isFinite, maximum.isFinite else { return .refused("输入数据无效") }
            let pressure: Float = maximum > 0 ? Float(max(0, min(1, force / maximum))) : 0.5
            samples.append(RealSample(point: point, pressure: pressure, time: Int64(micros)))
        }
        return .ready(samples)
    }
    /// Fill one bounded native buffer directly; no mapped scalar array survives beside Data.
    private func scalarData<T>(_ samples: [RealSample], value: (RealSample) -> T) -> Data {
        var data = Data(count: samples.count * MemoryLayout<T>.stride)
        data.withUnsafeMutableBytes { (destination: UnsafeMutableRawBufferPointer) in
            for (index, sample) in samples.enumerated() {
                var scalar = value(sample)
                withUnsafeBytes(of: &scalar) { source in
                    destination.baseAddress!.advanced(by: index * MemoryLayout<T>.stride)
                        .copyMemory(from: source.baseAddress!, byteCount: source.count)
                }
            }
        }
        return data
    }
    private func offerReal(_ samples: [RealSample], phase: PointerPhase) -> PreviewInputResult {
        // Four bounded native scalar buffers cross once; no per-point Kotlin callbacks or retained UITouchs.
        ApplePreviewInput.shared.offer(notebook: note, phase: phase, eventTimeMicros: samples.last?.time ?? 0,
            xs: scalarData(samples) { Double($0.point.x) }, ys: scalarData(samples) { Double($0.point.y) },
            pressures: scalarData(samples) { $0.pressure }, times: scalarData(samples) { $0.time })
    }
    private func preparedSamples(_ touch: UITouch, event: UIEvent?, phase: PointerPhase) -> [RealSample]? {
        switch realSamples(touch, event: event, phase: phase) {
        case .ready(let samples): return samples
        case .refused(let message): rejectInput(message); return nil
        }
    }
    private func rejectInput(_ message: String) {
        cancelInk()
        failed(message + "；本笔未提交")
    }
    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard scale > 0, !suppressSequence else { return }
        if active != nil && !ownsInput { cancelInk() }
        if note.isReadOnly {
            if !navigating { cancelInk(); navigating = true }
            navigate(readOnlyTouches(event), moving: false); return
        }
        if active?.type == .pencil { return }
        let direct = fingers(event)
        if navigating || direct.count >= 2 || (tool == .pen && !fingerDrawing && !direct.isEmpty) {
            if !navigating { cancelInk(); navigating = true }
            navigate(direct, moving: false); return
        }
        if tool == .image && !editingTextBoxActive {
            guard imageTouch == nil else { return }
            guard !note.hasActiveStroke else { failed("其他画布正在输入，请完成后重试"); return }
            guard let touch = touches.first(where: { $0.type == .pencil || $0.type == .direct }) else { return }
            guard let point = pagePoint(touch) else { return }
            let hit = ImageOrderSessionFacade.shared.hitTestImage(
                notebook: note,
                sceneX: Double(point.x),
                sceneY: Double(point.y)
            )
            imageTouch = touch
            imageDragTarget = hit
            imageDragStart = point
            imageDragCurrent = point
            imageMoved = false
            selectedImageId = hit?.id
            onImageSelected?(hit)
            setNeedsDisplay()
            return
        }
        if editingTextBoxActive || tool == .text {
            guard textTapTouch == nil else { return }
            guard let touch = touches.first(where: { $0.type == .pencil || $0.type == .direct }) else { return }
            guard let point = pagePoint(touch) else { return }
            if !editingTextBoxActive {
                guard (0...note.currentPage.width).contains(point.x), (0...note.currentPage.height).contains(point.y) else { return }
            }
            textTapTouch = touch
            textTapPoint = point
            return
        }
        if tool != .pen {
            guard toolTouch == nil else { return }
            guard !note.hasActiveStroke else { failed("其他画布正在输入，请完成后重试"); return }
            guard let touch = touches.first(where: { $0.type == .pencil || $0.type == .direct }) else { return }
            guard let points = pagePoints(touch, event: event) else { rejectToolGesture(); return }
            guard let p = points.first else { return }
            toolTouch = touch
            if tool == .eraser {
                eraserPoints = points
                eraserPath = UIBezierPath(); eraserPath?.move(to: p)
                for q in points.dropFirst() { eraserPath?.addLine(to: q) }
            } else if let b = selectionBounds(), p.x >= b.minX, p.x <= b.maxX, p.y >= b.minY, p.y <= b.maxY {
                lassoDragStart = p; lassoDragCurrent = p
            } else {
                lassoPolygon = points
                lassoPath = UIBezierPath(); lassoPath?.move(to: p)
                for q in points.dropFirst() { lassoPath?.addLine(to: q) }
            }
            setNeedsDisplay(); return
        }
        guard active == nil, let touch = touches.first(where: { $0.type == .pencil || ($0.type == .direct && fingerDrawing) }) else { return }
        guard !note.hasActiveStroke else { failed("其他画布正在输入，请完成后重试"); return }
        guard let samples = preparedSamples(touch, event: event, phase: .down), let first = samples.first else { return }
        _ = beginInk(samples, first: first.point, touch: touch)
    }
    private func beginInk(_ samples: [RealSample], first p: CGPoint, touch: UITouch? = nil) -> Bool {
        guard (0...note.currentPage.width).contains(p.x), (0...note.currentPage.height).contains(p.y) else { return false }
        let pen = note.edit(request: PreviewEditSelectPen(argb: penColor, width: penWidth, kind: penKind))
        guard pen.accepted else { failed(previewFailureMessage(pen.failure)); return false }
        let result = offerReal(samples, phase: .down)
        guard result.admitted else { rejectInput(previewFailureMessage(result.failure)); return false }
        inputOperation = note.activeInputOperationId
        inputWindow?.acceptedInput(from: self)
        active = touch; path = UIBezierPath(); path?.lineCapStyle = .round; path?.lineJoinStyle = .round
        path?.move(to: p); path?.addLine(to: CGPoint(x: p.x + 0.01, y: p.y)); setNeedsDisplay()
        for sample in samples.dropFirst() {
            path?.addLine(to: sample.point)
        }
        return true
    }
    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        if note.isReadOnly { navigate(readOnlyTouches(event), moving: true); return }
        if navigating { navigate(fingers(event), moving: true); return }
        if let imgTouch = imageTouch, touches.contains(imgTouch) {
            guard let point = pagePoint(imgTouch), let start = imageDragStart else { return }
            imageDragCurrent = point
            if hypot(point.x - start.x, point.y - start.y) > 2.0 {
                imageMoved = true
            }
            if imageDragTarget != nil { setNeedsDisplay() }
            return
        }
        if tool == .image && !editingTextBoxActive { return }
        if let tapTouch = textTapTouch, touches.contains(tapTouch) { return }
        if tool == .image && !editingTextBoxActive {
            guard imageTouch == nil else { return }
            guard !note.hasActiveStroke else { failed("其他画布正在输入，请完成后重试"); return }
            guard let touch = touches.first(where: { $0.type == .pencil || $0.type == .direct }) else { return }
            guard let point = pagePoint(touch) else { return }
            let hit = ImageOrderSessionFacade.shared.hitTestImage(
                notebook: note,
                sceneX: Double(point.x),
                sceneY: Double(point.y)
            )
            imageTouch = touch
            imageDragTarget = hit
            imageDragStart = point
            imageDragCurrent = point
            imageMoved = false
            selectedImageId = hit?.id
            onImageSelected?(hit)
            setNeedsDisplay()
            return
        }
        if editingTextBoxActive || tool == .text { return }
        if tool != .pen {
            guard !suppressSequence, let touch = toolTouch, touches.contains(touch) else { return }
            guard let points = pagePoints(touch, event: event) else { rejectToolGesture(); return }
            for p in points {
                guard appendToolPoint(p) else { return }
            }
            setNeedsDisplay(); return
        }
        guard !suppressSequence, let active = active, touches.contains(active), ownsInput else { return }
        guard let samples = preparedSamples(active, event: event, phase: .move) else { return }
        moveInk(samples)
    }
    private func moveInk(_ samples: [RealSample]) {
        let result = offerReal(samples, phase: .move)
        guard result.admitted else { rejectInput(previewFailureMessage(result.failure)); return }
        for sample in samples {
            path?.addLine(to: sample.point)
        }
        setNeedsDisplay()
    }
    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        if note.isReadOnly {
            let remaining = readOnlyTouches(event, excluding: touches)
            if remaining.isEmpty {
                let settled = viewportGestureMoved
                navigating = false; navTouches = []; viewportGestureMoved = false
                if settled { onViewportGestureSettled?() }
            } else { navigate(remaining, moving: false) }
            return
        }
        let remaining = fingers(event, excluding: touches)
        if navigating {
            if remaining.isEmpty {
                let settled = viewportGestureMoved
                navigating = false; navTouches = []; viewportGestureMoved = false
                if settled { onViewportGestureSettled?() }
            } else { navigate(remaining, moving: false) }
            return
        }
        if let imgTouch = imageTouch, touches.contains(imgTouch) {
            let point = pagePoint(imgTouch) ?? imageDragCurrent
            let target = imageDragTarget
            let start = imageDragStart
            let moved = imageMoved
            imageTouch = nil; imageDragTarget = nil; imageDragStart = nil; imageDragCurrent = nil; imageMoved = false
            if let target, moved, let start, let point {
                onImageMoved?(target.id, Double(point.x - start.x), Double(point.y - start.y))
            }
            setNeedsDisplay()
            return
        }
        if tool == .image && !editingTextBoxActive { return }
        if let tapTouch = textTapTouch, touches.contains(tapTouch) {
            let point = pagePoint(tapTouch) ?? textTapPoint
            textTapTouch = nil; textTapPoint = nil
            if let point { onTextCanvasTap?(point) }
            return
        }
        if tool == .image && !editingTextBoxActive {
            guard imageTouch == nil else { return }
            guard !note.hasActiveStroke else { failed("其他画布正在输入，请完成后重试"); return }
            guard let touch = touches.first(where: { $0.type == .pencil || $0.type == .direct }) else { return }
            guard let point = pagePoint(touch) else { return }
            let hit = ImageOrderSessionFacade.shared.hitTestImage(
                notebook: note,
                sceneX: Double(point.x),
                sceneY: Double(point.y)
            )
            imageTouch = touch
            imageDragTarget = hit
            imageDragStart = point
            imageDragCurrent = point
            imageMoved = false
            selectedImageId = hit?.id
            onImageSelected?(hit)
            setNeedsDisplay()
            return
        }
        if editingTextBoxActive || tool == .text { return }
        if tool != .pen {
            guard let touch = toolTouch, touches.contains(touch) else { return }
            // UIKit may deliver the whole final segment as coalesced touches; consume them before committing.
            guard let terminal = pagePoints(touch, event: event) else { rejectToolGesture(); return }
            for point in terminal.dropLast() {
                if !appendToolPoint(point) { return }
            }
            if let last = terminal.last, !appendToolPoint(last, lift: true) { return }
            toolTouch = nil
            if tool == .eraser, !eraserPoints.isEmpty {
                let before = note.changeVersion
                let path = eraserPoints.map { PointD(x: $0.x, y: $0.y) }
                let result = note.edit(request: PreviewEditEraseStrokes(path: path, radius: eraserRadius))
                if !result.accepted { failed(previewFailureMessage(result.failure)) }
                else if result.rootRevision != before { changed() }
            } else if let start = lassoDragStart, let current = lassoDragCurrent {
                let dx = current.x - start.x, dy = current.y - start.y
                if dx != 0 || dy != 0 {
                    let result = note.edit(request: PreviewEditTransformSelection(dx: dx, dy: dy, scaleFactor: 1.0, anchor: PointD(x: 0.0, y: 0.0)))
                    if !result.accepted { failed(previewFailureMessage(result.failure)) } else { changed() }
                }
            } else if lassoPolygon.count >= 3 {
                let polygon = lassoPolygon.map { PointD(x: $0.x, y: $0.y) }
                let result = note.edit(request: PreviewEditLassoSelect(polygon: polygon))
                if !result.accepted { failed(previewFailureMessage(result.failure)) }
            }
            clearToolGesture(); setNeedsDisplay(); return
        }
        if suppressSequence { if remaining.isEmpty { suppressSequence = false }; return }
        guard let active = active, touches.contains(active), ownsInput else { return }
        guard let samples = preparedSamples(active, event: event, phase: .up) else { return }
        endInk(samples, suppressFollowingTouches: !remaining.isEmpty)
    }
    private func endInk(_ samples: [RealSample], suppressFollowingTouches: Bool) {
        let previousRevision = note.changeVersion
        let result = offerReal(samples, phase: .up)
        guard result.admitted else { rejectInput(previewFailureMessage(result.failure)); return }
        clearPressurePreview()
        self.active = nil; inputOperation = nil; path = nil; suppressSequence = suppressFollowingTouches
        switch result.disposition {
        case .committed:
            renderModel?.retainCommittedAppend(view: self, previousRevision: previousRevision)
            changed()
        case .pendingCommit: failed("已完成笔迹尚未提交，已保留，请重试保存")
        default: failed(previewFailureMessage(result.failure))
        }
        setNeedsDisplay()
    }
    #if DEBUG
    func beginInkForTesting(at point: CGPoint, time: Int64, pressure: Float = 1) -> Bool {
        beginInk([RealSample(point: point, pressure: pressure, time: time)], first: point)
    }
    func moveInkForTesting(to point: CGPoint, time: Int64, pressure: Float = 1) {
        moveInk([RealSample(point: point, pressure: pressure, time: time)])
    }
    func endInkForTesting(at point: CGPoint, time: Int64, pressure: Float = 1) {
        endInk([RealSample(point: point, pressure: pressure, time: time)], suppressFollowingTouches: false)
    }
    #endif
    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        if let imgTouch = imageTouch, touches.contains(imgTouch) {
            clearToolGesture(); setNeedsDisplay(); return
        }
        if let toolTouch, !touches.contains(toolTouch) { return }
        cancelInk()
    }
    /** Page coordinates through the same viewport inverse as ink input, coalesced for density. */
    private func pagePoints(_ touch: UITouch, event: UIEvent?) -> [CGPoint]? {
        guard scale > 0 else { return [] }
        guard let touches = event?.coalescedTouches(for: touch), !touches.isEmpty else {
            return pagePoint(touch).map { [$0] } ?? []
        }
        guard touches.count <= maxToolPathPoints else { return nil }
        return touches.compactMap(pagePoint)
    }
    private func pagePoint(_ touch: UITouch) -> CGPoint? {
        guard scale > 0 else { return nil }
        let raw = touch.location(in: self)
        let x = (raw.x - offsetX) / scale, y = (raw.y - offsetY) / scale
        guard x.isFinite, y.isFinite, abs(x) <= 1e9, abs(y) <= 1e9 else { return nil }
        return CGPoint(x: x, y: y)
    }
    private func rejectToolGesture() {
        clearToolGesture()
        setNeedsDisplay()
        failed("工具轨迹超过4096点，本次操作未提交，请分段重试")
    }
    private func appendToolPoint(_ point: CGPoint, lift: Bool = false) -> Bool {
        if tool == .eraser {
            if lift && eraserPoints.last == point { return true }
            guard eraserPoints.count < maxToolPathPoints else { rejectToolGesture(); return false }
            eraserPoints.append(point); eraserPath?.addLine(to: point)
        } else if lassoDragStart != nil {
            lassoDragCurrent = point
        } else if let last = lassoPolygon.last, abs(point.x - last.x) + abs(point.y - last.y) > 1.0 {
            guard lassoPolygon.count < maxToolPathPoints else { rejectToolGesture(); return false }
            lassoPolygon.append(point); lassoPath?.addLine(to: point)
        }
        return true
    }
    struct TextBoxRenderDiagnostic {
        let id: String
        let substituted: Bool
        let overflowing: Bool
        let logicalRect: CGRect
        let fontRequest: String?
    }

    func textBoxRenderDiagnostics() -> [TextBoxRenderDiagnostic] {
        let boxes = TextBoxSessionFacade.shared.listTextBoxes(
            notebook: note,
            availableFonts: Set<String>(),
            fallbackFont: TextBoxFontRules.shared.DEFAULT_FALLBACK_FONT
        )
        return boxes.map { box in
            let rect = CGRect(x: box.x, y: box.y, width: box.width, height: box.height)
            let metrics = TextBoxOverlayView.measureLayout(
                text: box.text,
                style: .fromSharedStyle(box.style),
                logicalBoxSize: rect.size
            )
            return TextBoxRenderDiagnostic(
                id: box.id,
                substituted: metrics.resolvedFont.substituted,
                overflowing: metrics.isOverflowing,
                logicalRect: rect,
                fontRequest: box.style.fontRequest
            )
        }
    }

    struct ImageRenderDiagnostic {
        let id: String
        let sha256: String
        let format: ImageFormatKind
        let exifOrientation: Int
        let sourcePixelSize: CGSize
        let decodedPixelSize: CGSize?
        let bounds: CGRect
        let transform: CGAffineTransform
        let decodedAvailable: Bool
    }

    func imageRenderDiagnostics() -> [ImageRenderDiagnostic] {
        let images = ImageOrderSessionFacade.shared.listImages(notebook: note)
        return images.map { box in
            let rect = CGRect(
                x: box.bounds.left,
                y: box.bounds.top,
                width: box.bounds.right - box.bounds.left,
                height: box.bounds.bottom - box.bounds.top
            )
            let reqW = max(64, min(2048, Int(rect.width * max(scale, 0.25))))
            let reqH = max(64, min(2048, Int(rect.height * max(scale, 0.25))))
            let decoded = imageStore?.decodeSubsampled(
                sha256: box.sha256,
                pixelWidth: Int(box.pixelWidth),
                pixelHeight: Int(box.pixelHeight),
                exifOrientation: Int(box.exifOrientation),
                requiredWidth: reqW,
                requiredHeight: reqH
            )
            let decodedSize = decoded?.cgImage.map { CGSize(width: $0.width, height: $0.height) }
            let m = box.transform
            return ImageRenderDiagnostic(
                id: box.id,
                sha256: box.sha256,
                format: box.format,
                exifOrientation: Int(box.exifOrientation),
                sourcePixelSize: CGSize(width: Int(box.pixelWidth), height: Int(box.pixelHeight)),
                decodedPixelSize: decodedSize,
                bounds: rect,
                transform: CGAffineTransform(a: m.a, b: m.b, c: m.c, d: m.d, tx: m.tx, ty: m.ty),
                decodedAvailable: decoded != nil
            )
        }
    }

    private func drawCachedStroke(_ stroke: CachedStroke, in c: CGContext) {
        c.saveGState(); c.concatenate(stroke.transform)
        if let dot = stroke.dot {
            stroke.color.setFill()
            c.fillEllipse(in: CGRect(x: dot.x - stroke.width / 2, y: dot.y - stroke.width / 2, width: stroke.width, height: stroke.width))
        } else { stroke.color.setStroke(); stroke.path.lineWidth = stroke.width; stroke.path.stroke() }
        c.restoreGState()
    }

    private func drawMixedScene(textBoxes: [TextBoxViewModel], images: [ImageBoxViewModel], in c: CGContext) {
        let boxById = Dictionary(uniqueKeysWithValues: textBoxes.map { ($0.id, $0) })
        let imageById = Dictionary(uniqueKeysWithValues: images.map { ($0.id, $0) })
        let order = ImageOrderSessionFacade.shared.pageDrawOrder(notebook: note)
        UIGraphicsPushContext(c)
        defer { UIGraphicsPopContext() }
        for objectId in order {
            if let stroke = cachedStrokesById[objectId] {
                drawCachedStroke(stroke, in: c)
            } else if let img = imageById[objectId] {
                drawSingleImage(img, in: c)
            } else if let box = boxById[objectId] {
                drawSingleTextBox(box, in: c)
            }
        }
    }

    private func drawSingleImage(_ box: ImageBoxViewModel, in c: CGContext) {
        let rect = CGRect(
            x: box.bounds.left,
            y: box.bounds.top,
            width: box.bounds.right - box.bounds.left,
            height: box.bounds.bottom - box.bounds.top
        )
        let dx: CGFloat
        let dy: CGFloat
        if imageDragTarget?.id == box.id, imageMoved, let start = imageDragStart, let current = imageDragCurrent {
            dx = current.x - start.x
            dy = current.y - start.y
        } else {
            dx = 0
            dy = 0
        }
        let reqW = max(64, min(2048, Int(rect.width * max(scale, 0.25))))
        let reqH = max(64, min(2048, Int(rect.height * max(scale, 0.25))))
        let decoded = imageStore?.decodeSubsampled(
            sha256: box.sha256,
            pixelWidth: Int(box.pixelWidth),
            pixelHeight: Int(box.pixelHeight),
            exifOrientation: Int(box.exifOrientation),
            requiredWidth: reqW,
            requiredHeight: reqH
        )
        c.saveGState()
        if dx != 0 || dy != 0 {
            c.translateBy(x: dx, y: dy)
        }
        if let decoded {
            c.saveGState()
            let m = box.transform
            c.concatenate(CGAffineTransform(a: m.a, b: m.b, c: m.c, d: m.d, tx: m.tx, ty: m.ty))
            decoded.draw(in: CGRect(x: 0, y: 0, width: Int(box.pixelWidth), height: Int(box.pixelHeight)))
            c.restoreGState()
        } else {
            UIColor.systemGray5.setFill()
            UIBezierPath(rect: rect).fill()
            UIColor.systemOrange.setStroke()
            let border = UIBezierPath(rect: rect)
            border.lineWidth = 1.5 / max(scale, 0.25)
            border.setLineDash([5, 3], count: 2, phase: 0)
            border.stroke()
        }
        if selectedImageId == box.id {
            let selection = UIBezierPath(rect: rect)
            UIColor.systemBlue.setStroke()
            selection.lineWidth = 2.0 / max(scale, 0.25)
            selection.stroke()
        }
        c.restoreGState()
    }

    private func drawSingleTextBox(_ box: TextBoxViewModel, in c: CGContext) {
        let rect = CGRect(x: box.x, y: box.y, width: box.width, height: box.height)
        let isSelected = editingTextBoxId == box.id
        let metrics = TextBoxOverlayView.measureLayout(
            text: box.text,
            style: .fromSharedStyle(box.style),
            logicalBoxSize: rect.size
        )
        let hasWarning = metrics.resolvedFont.substituted || metrics.isOverflowing
        let border = UIBezierPath(roundedRect: rect, cornerRadius: 4)
        let borderColor: UIColor = isSelected
            ? .systemBlue
            : (hasWarning ? .systemOrange : UIColor.systemGray4.withAlphaComponent(0.5))
        borderColor.setStroke()
        border.lineWidth = (isSelected || hasWarning ? 1.5 : 0.75) / max(scale, 0.25)
        if hasWarning && !isSelected {
            border.setLineDash([5, 3], count: 2, phase: 0)
        }
        border.stroke()
        let paragraph = NSMutableParagraphStyle()
        paragraph.lineBreakMode = .byWordWrapping
        let attributes: [NSAttributedString.Key: Any] = [
            .font: metrics.resolvedFont.font,
            .foregroundColor: inkColor(box.style.argb),
            .paragraphStyle: paragraph,
        ]
        let insetRect = rect.insetBy(dx: 4, dy: 4)
        c.saveGState()
        c.clip(to: insetRect)
        (box.text as NSString).draw(
            with: insetRect,
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: attributes,
            context: nil
        )
        c.restoreGState()
        if hasWarning {
            let badgeText: String
            if metrics.resolvedFont.substituted && metrics.isOverflowing {
                badgeText = "替·溢出"
            } else if metrics.resolvedFont.substituted {
                badgeText = "替"
            } else {
                badgeText = "溢出"
            }
            let badgeFont = UIFont.boldSystemFont(ofSize: 10)
            let badgeAttrs: [NSAttributedString.Key: Any] = [
                .font: badgeFont,
                .foregroundColor: UIColor.white,
            ]
            let textSize = (badgeText as NSString).size(withAttributes: badgeAttrs)
            let badgeRect = CGRect(
                x: max(rect.minX, rect.maxX - textSize.width - 8),
                y: max(rect.minY, rect.maxY - textSize.height - 4),
                width: textSize.width + 8,
                height: textSize.height + 4
            )
            UIColor.systemOrange.setFill()
            UIBezierPath(roundedRect: badgeRect, cornerRadius: 3).fill()
            (badgeText as NSString).draw(
                at: CGPoint(x: badgeRect.minX + 4, y: badgeRect.minY + 2),
                withAttributes: badgeAttrs
            )
        }
    }
    private func clearToolGesture() {
        toolTouch = nil; textTapTouch = nil; textTapPoint = nil
        imageTouch = nil; imageDragTarget = nil; imageDragStart = nil; imageDragCurrent = nil; imageMoved = false
        eraserPoints = []; eraserPath = nil
        lassoPolygon = []; lassoPath = nil; lassoDragStart = nil; lassoDragCurrent = nil
    }
    /// Page-space union bounds of the current lasso selection; nil when nothing is selected.
    private func selectionBounds() -> CGRect? {
        let ids = Set(note.selectedStrokeIds.map { $0.value })
        if ids.isEmpty { return nil }
        var result: CGRect? = nil
        for i in 0..<note.strokeCount {
            let stroke = note.stroke(index: i)
            if ids.contains(stroke.id.value) {
                let b = stroke.bounds()
                let rect = CGRect(x: b.left, y: b.top, width: b.right - b.left, height: b.bottom - b.top)
                result = result == nil ? rect : result!.union(rect)
            }
        }
        return result
    }
    func cancelInk() {
        clearPressurePreview()
        if ownsInput { note.cancelStroke() }
        clearToolGesture()
        active = nil; inputOperation = nil; path = nil; navigating = false; viewportGestureMoved = false; navTouches = []; suppressSequence = false; setNeedsDisplay()
    }
}
