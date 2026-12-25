import NoteCanvasPrototype
import SwiftUI
import UIKit

/// Parallel iOS textbox editor overlay (OBJ-01/02 MVP), compiled in the `NoteCorePreview` app target.
///
/// Strictly distinguishes active IME marked text (`textView.markedTextRange != nil`) from confirmed
/// text; never writes unconfirmed composing text into the canonical document authority, and never
/// mutates canonical text on cancel.
final class TextBoxOverlayView: UIView, UITextViewDelegate {
    struct Style: Equatable {
        var sizePoints: Double = 18
        var argb: UInt32 = 0xff253247
        var bold: Bool = false
        var fontRequest: String?

        func toSharedStyle() -> TextBoxStyle {
            TextBoxStyle(
                sizePoints: sizePoints,
                argb: Int32(bitPattern: argb),
                bold: bold,
                fontRequest: fontRequest
            )
        }

        static func fromSharedStyle(_ shared: TextBoxStyle) -> Style {
            Style(
                sizePoints: shared.sizePoints,
                argb: UInt32(bitPattern: shared.argb),
                bold: shared.bold,
                fontRequest: shared.fontRequest
            )
        }
    }

    struct ResolvedFont {
        let font: UIFont
        let substituted: Bool
        let notice: String?
    }

    struct LayoutMetrics {
        let resolvedFont: ResolvedFont
        let contentHeight: CGFloat
        let availableHeight: CGFloat
        let isOverflowing: Bool
        let overflowNotice: String?

        var combinedNotice: String? {
            let parts = [resolvedFont.notice, overflowNotice].compactMap { $0 }.filter { !$0.isEmpty }
            return parts.isEmpty ? nil : parts.joined(separator: "\n")
        }
    }

    static func measureLayout(text: String, style: Style, logicalBoxSize: CGSize) -> LayoutMetrics {
        let resolved = resolveFont(
            requested: style.fontRequest,
            size: CGFloat(style.sizePoints),
            bold: style.bold
        )
        let availableWidth = max(1, logicalBoxSize.width - 8)
        let availableHeight = max(1, logicalBoxSize.height - 8)
        let paragraph = NSMutableParagraphStyle()
        paragraph.lineBreakMode = .byWordWrapping
        let measuredHeight: CGFloat
        if text.isEmpty {
            measuredHeight = 0
        } else {
            let rect = (text as NSString).boundingRect(
                with: CGSize(width: availableWidth, height: .greatestFiniteMagnitude),
                options: [.usesLineFragmentOrigin, .usesFontLeading],
                attributes: [
                    .font: resolved.font,
                    .paragraphStyle: paragraph,
                ],
                context: nil
            )
            measuredHeight = ceil(rect.height)
        }
        let overflowing = !text.isEmpty && measuredHeight > availableHeight + 0.5
        let overflowNotice = overflowing ? "文本超出逻辑框（原正文与字号已保留，未裁剪或缩字）" : nil
        return LayoutMetrics(
            resolvedFont: resolved,
            contentHeight: measuredHeight,
            availableHeight: availableHeight,
            isOverflowing: overflowing,
            overflowNotice: overflowNotice
        )
    }

    static let sizePresets: [Double] = [14, 18, 26]
    static let colorPalette: [(label: String, argb: UInt32)] = [
        ("黑", 0xff253247),
        ("蓝", 0xff3568be),
        ("红", 0xffce4d52),
        ("绿", 0xff21816b),
    ]

    static func resolveFont(requested: String?, size: CGFloat, bold: Bool) -> ResolvedFont {
        let fallback = bold ? UIFont.boldSystemFont(ofSize: size) : UIFont.systemFont(ofSize: size)
        guard let requested, !requested.isEmpty else {
            return ResolvedFont(font: fallback, substituted: false, notice: nil)
        }
        if let custom = UIFont(name: requested, size: size) {
            return ResolvedFont(font: custom, substituted: false, notice: nil)
        }
        return ResolvedFont(
            font: fallback,
            substituted: true,
            notice: "字体「\(requested)」缺失，已临时替代为系统字体（原字体名已保留）"
        )
    }

    var onCreate: ((_ x: Double, _ y: Double, _ text: String, _ style: Style, _ compositionConfirmed: Bool) -> String?)?
    var onCommit: ((_ id: String, _ text: String, _ style: Style, _ compositionConfirmed: Bool) -> Bool)?
    var onDelete: ((_ id: String) -> Void)?
    var onCancel: (() -> Void)?
    var onClosed: (() -> Void)?

    private(set) var currentBoxId: String?
    private(set) var draftOrigin: CGPoint?
    private(set) var logicalBoxSize = CGSize(
        width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
        height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT
    )
    private(set) var lastLayoutMetrics: LayoutMetrics?
    private var activeStyle = Style()
    private var committing = false

    private let noticeLabel = UILabel()
    let textView = UITextView()
    private var sizeButtons: [(Double, UIButton)] = []
    private var boldButton: UIButton?
    private var colorButtons: [(UInt32, UIButton)] = []
    private var deleteButton: UIButton?

    var currentStyle: Style { activeStyle }
    var isOpen: Bool { (currentBoxId != nil || draftOrigin != nil) && !isHidden }
    var isCreatingNew: Bool { currentBoxId == nil && draftOrigin != nil }
    var isCompositionConfirmed: Bool { textView.markedTextRange == nil }
    var isOverflowing: Bool { lastLayoutMetrics?.isOverflowing == true }
    var isFontSubstituted: Bool { lastLayoutMetrics?.resolvedFont.substituted == true }
    var visibleNoticeText: String? { noticeLabel.isHidden ? nil : noticeLabel.text }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isHidden = true
        accessibilityIdentifier = "textbox-overlay"
        backgroundColor = .systemBackground
        layer.cornerRadius = 12
        layer.borderWidth = 1
        layer.borderColor = UIColor.systemGray4.cgColor

        noticeLabel.font = .systemFont(ofSize: 12)
        noticeLabel.textColor = .systemOrange
        noticeLabel.isHidden = true
        noticeLabel.numberOfLines = 0
        noticeLabel.accessibilityIdentifier = "textbox-font-notice"

        textView.font = .systemFont(ofSize: 18)
        textView.delegate = self
        textView.isEditable = true
        textView.isSelectable = true
        textView.allowsEditingTextAttributes = false
        textView.layer.cornerRadius = 8
        textView.layer.borderWidth = 1
        textView.layer.borderColor = UIColor.systemGray5.cgColor
        textView.accessibilityIdentifier = "textbox-editor-input"

        var styleViews: [UIView] = []
        for size in Self.sizePresets {
            let button = makeButton("\(Int(size))") { [weak self] in
                self?.selectSize(size)
            }
            button.accessibilityIdentifier = "textbox-size-\(Int(size))"
            sizeButtons.append((size, button))
            styleViews.append(button)
        }
        let boldBtn = makeButton("B") { [weak self] in
            self?.toggleBold()
        }
        boldBtn.accessibilityIdentifier = "textbox-bold"
        boldButton = boldBtn
        styleViews.append(boldBtn)

        for entry in Self.colorPalette {
            let button = makeButton(entry.label) { [weak self] in
                self?.selectColor(entry.argb)
            }
            button.setTitleColor(Self.uiColor(from: entry.argb), for: .normal)
            button.accessibilityIdentifier = "textbox-color-\(entry.label)"
            colorButtons.append((entry.argb, button))
            styleViews.append(button)
        }

        let styleBar = UIStackView(arrangedSubviews: styleViews)
        styleBar.axis = .horizontal
        styleBar.spacing = 6
        styleBar.distribution = .fillEqually

        let cancelBtn = makeButton("取消") { [weak self] in
            self?.cancelCurrent()
        }
        cancelBtn.accessibilityIdentifier = "textbox-cancel"

        let delBtn = makeButton("删除") { [weak self] in
            guard let self, let id = self.currentBoxId else { return }
            self.onDelete?(id)
            self.closeInternal()
        }
        delBtn.setTitleColor(.systemRed, for: .normal)
        delBtn.accessibilityIdentifier = "textbox-delete"
        deleteButton = delBtn

        let doneBtn = makeButton("完成") { [weak self] in
            _ = self?.commitAndClose(forceFinish: true)
        }
        doneBtn.accessibilityIdentifier = "textbox-done"

        let actionBar = UIStackView(arrangedSubviews: [cancelBtn, delBtn, doneBtn])
        actionBar.axis = .horizontal
        actionBar.spacing = 8
        actionBar.distribution = .fillEqually

        let stack = UIStackView(arrangedSubviews: [noticeLabel, textView, styleBar, actionBar])
        stack.axis = .vertical
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: topAnchor, constant: 8),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -12),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -8),
            textView.heightAnchor.constraint(greaterThanOrEqualToConstant: 72)
        ])
    }

    required init?(coder: NSCoder) { fatalError("Programmatic only") }

    private static func uiColor(from argb: UInt32) -> UIColor {
        let r = CGFloat((argb >> 16) & 0xff) / 255.0
        let g = CGFloat((argb >> 8) & 0xff) / 255.0
        let b = CGFloat(argb & 0xff) / 255.0
        let a = CGFloat((argb >> 24) & 0xff) / 255.0
        return UIColor(red: r, green: g, blue: b, alpha: a)
    }

    private func makeButton(_ title: String, action: @escaping () -> Void) -> UIButton {
        let button = UIButton(type: .system)
        button.setTitle(title, for: .normal)
        button.backgroundColor = .secondarySystemBackground
        button.layer.cornerRadius = 8
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
        return button
    }

    func selectSize(_ points: Double) {
        activeStyle.sizePoints = points
        applyStyle()
    }

    func selectColor(_ argb: UInt32) {
        activeStyle.argb = argb
        applyStyle()
    }

    func toggleBold() {
        activeStyle.bold.toggle()
        applyStyle()
    }

    @discardableResult
    func copySelection(to pasteboard: UIPasteboard = .general) -> String? {
        let nsText = (textView.text ?? "") as NSString
        let range = textView.selectedRange
        guard range.length > 0, range.location != NSNotFound, range.location + range.length <= nsText.length else {
            return nil
        }
        let selected = nsText.substring(with: range)
        pasteboard.string = selected
        return selected
    }

    @discardableResult
    func pasteAtSelection(from pasteboard: UIPasteboard = .general) -> Bool {
        guard isCompositionConfirmed, let clip = pasteboard.string, !clip.isEmpty else { return false }
        if let textRange = textView.selectedTextRange {
            textView.replace(textRange, withText: clip)
            return true
        }
        let nsText = (textView.text ?? "") as NSString
        let range = textView.selectedRange
        let clampedLoc = max(0, min(range.location, nsText.length))
        let clampedLen = max(0, min(range.length, nsText.length - clampedLoc))
        let updated = nsText.replacingCharacters(in: NSRange(location: clampedLoc, length: clampedLen), with: clip)
        textView.text = updated
        textView.selectedRange = NSRange(location: clampedLoc + (clip as NSString).length, length: 0)
        return true
    }

    func openForCreate(
        at origin: CGPoint,
        style: Style = Style(),
        logicalBoxSize: CGSize = CGSize(
            width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
            height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT
        )
    ) {
        currentBoxId = nil
        draftOrigin = origin
        self.logicalBoxSize = logicalBoxSize
        activeStyle = style
        textView.text = ""
        deleteButton?.isHidden = true
        applyStyle()
        isHidden = false
        textView.becomeFirstResponder()
    }

    func openFor(
        id: String,
        text: String,
        style: Style,
        logicalBoxSize: CGSize = CGSize(
            width: TextBoxSessionFacade.shared.DEFAULT_WIDTH,
            height: TextBoxSessionFacade.shared.DEFAULT_HEIGHT
        )
    ) {
        currentBoxId = id
        draftOrigin = nil
        self.logicalBoxSize = logicalBoxSize
        activeStyle = style
        textView.text = text
        deleteButton?.isHidden = false
        applyStyle()
        isHidden = false
        textView.becomeFirstResponder()
    }

    func textViewDidChange(_ textView: UITextView) {
        refreshLayoutNotices()
    }

    func refreshLayoutNotices() {
        let metrics = Self.measureLayout(
            text: textView.text ?? "",
            style: activeStyle,
            logicalBoxSize: logicalBoxSize
        )
        lastLayoutMetrics = metrics
        noticeLabel.text = metrics.combinedNotice
        noticeLabel.isHidden = metrics.combinedNotice == nil
    }

    func commitCurrent(forceFinish: Bool = false) -> Bool {
        guard !committing else { return false }
        guard isOpen else { return true }
        committing = true
        defer { committing = false }

        if forceFinish, textView.markedTextRange != nil {
            textView.unmarkText()
        }
        let confirmed = isCompositionConfirmed
        let currentText = textView.text ?? ""
        if let id = currentBoxId {
            return onCommit?(id, currentText, activeStyle, confirmed) ?? false
        }
        if let origin = draftOrigin {
            guard let createdId = onCreate?(Double(origin.x), Double(origin.y), currentText, activeStyle, confirmed) else {
                return false
            }
            currentBoxId = createdId
            draftOrigin = nil
            deleteButton?.isHidden = false
            return true
        }
        return false
    }

    @discardableResult
    func commitAndClose(forceFinish: Bool = false) -> Bool {
        guard isOpen else { return true }
        guard commitCurrent(forceFinish: forceFinish) else { return false }
        closeInternal()
        return true
    }

    func cancelCurrent() {
        guard isOpen else { return }
        // Discard draft and any active IME marked text without modifying the canonical document.
        if textView.markedTextRange != nil {
            textView.unmarkText()
        }
        textView.text = ""
        onCancel?()
        closeInternal()
    }

    private func applyStyle() {
        let metrics = Self.measureLayout(
            text: textView.text ?? "",
            style: activeStyle,
            logicalBoxSize: logicalBoxSize
        )
        lastLayoutMetrics = metrics
        textView.font = metrics.resolvedFont.font
        textView.textColor = Self.uiColor(from: activeStyle.argb)
        noticeLabel.text = metrics.combinedNotice
        noticeLabel.isHidden = metrics.combinedNotice == nil

        for (size, button) in sizeButtons {
            let label = activeStyle.sizePoints == size ? "\(Int(size))✓" : "\(Int(size))"
            button.setTitle(label, for: .normal)
        }
        boldButton?.setTitle(activeStyle.bold ? "B✓" : "B", for: .normal)
        for (argb, button) in colorButtons {
            button.layer.borderWidth = activeStyle.argb == argb ? 1.5 : 0
            button.layer.borderColor = Self.uiColor(from: argb).cgColor
        }
    }

    private func closeInternal() {
        currentBoxId = nil
        draftOrigin = nil
        isHidden = true
        textView.resignFirstResponder()
        onClosed?()
    }
}

/// Weak reference holder allowing SwiftUI editor actions to inspect active IME state.
final class TextBoxOverlayRef {
    weak var view: TextBoxOverlayView?
}

/// Session descriptor driving `TextBoxOverlayHost` from SwiftUI.
struct TextBoxOverlaySession: Equatable {
    let token: UUID
    let boxId: String?
    let x: Double
    let y: Double
    let width: Double
    let height: Double
    let initialText: String
    let initialStyle: TextBoxOverlayView.Style
}

struct TextBoxOverlayHost: UIViewRepresentable {
    let session: TextBoxOverlaySession?
    let onBindView: (TextBoxOverlayView?) -> Void
    let onCreate: (Double, Double, String, TextBoxOverlayView.Style, Bool) -> String?
    let onCommit: (String, String, TextBoxOverlayView.Style, Bool) -> Bool
    let onDelete: (String) -> Void
    let onCancel: () -> Void
    let onClosed: () -> Void

    final class Coordinator {
        var activeToken: UUID?
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> TextBoxOverlayView {
        let view = TextBoxOverlayView(frame: .zero)
        bindCallbacks(view)
        onBindView(view)
        return view
    }

    func updateUIView(_ view: TextBoxOverlayView, context: Context) {
        bindCallbacks(view)
        onBindView(view)
        if context.coordinator.activeToken == session?.token { return }
        context.coordinator.activeToken = session?.token
        guard let session else {
            if view.isOpen { view.cancelCurrent() }
            return
        }
        let boxSize = CGSize(width: session.width, height: session.height)
        if let boxId = session.boxId {
            view.openFor(id: boxId, text: session.initialText, style: session.initialStyle, logicalBoxSize: boxSize)
        } else {
            view.openForCreate(at: CGPoint(x: session.x, y: session.y), style: session.initialStyle, logicalBoxSize: boxSize)
        }
    }

    static func dismantleUIView(_ view: TextBoxOverlayView, coordinator: Coordinator) {
        coordinator.activeToken = nil
    }

    private func bindCallbacks(_ view: TextBoxOverlayView) {
        view.onCreate = onCreate
        view.onCommit = onCommit
        view.onDelete = onDelete
        view.onCancel = onCancel
        view.onClosed = onClosed
    }
}
